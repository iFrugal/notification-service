# notification-service 1.5.0

1.5.0 builds on 1.4.0: everything in the [1.4.0 release notes](./RELEASE_NOTES_1.4.0.md) applies.
It adds event routing and durable dispatch: an application emits domain events, and the library decides who gets what on which channel, records every decision, and sends with durable retries (DD-41 to DD-43).
Everything new is opt-in; nothing behaves differently unless you add `notification-routing` and set `notification.routing.enabled=true`.

## Highlights

- **Event routing (DD-41).**
  The new `notification-routing` module turns a `NotificationEvent` (`ORDER_SHIPPED`, `PAYMENT_FAILED`) into one recorded decision per channel and recipient, through rules in `notification.routing.rules`, your `RecipientResolver`, and a gate pipeline: built-in channel and event switches, your `ChannelGate`s (policies and preferences; `mandatory` rules skip preferences), and a reachability check.
  Rules are validated at startup; `shadow` mode records what would be sent and sends nothing; `max-age` drops a stale message instead of sending it late.
  Routing is idempotent: a redelivered event changes nothing.
- **Durable dispatch (DD-43).**
  Each allowed decision is a `PENDING` dispatch that the dispatcher sends through the normal send path with the idempotency key `eventId:channel:recipientKey`.
  Transient failures, rate limits and unclassified errors are retried with exponential backoff, jitter and Retry-After up to a per-channel attempt limit; permanent failures are `DEAD` at once; ambiguous ones are `DEAD` and never retried blindly; a push user without devices is `SKIPPED`.
  `DispatchAdminService` lists dispatches and requeues dead or expired ones.
  Several replicas can dispatch: claims use `FOR UPDATE SKIP LOCKED` and outcomes are fenced by the lease owner.
- **JDBC outbox event source (DD-42).**
  `JdbcOutboxEventSource` reads your transactional outbox table with `SELECT` only, with a per-consumer cursor, lease and processed set, and delivers every row exactly once even when ids commit out of order; it holds no connection between polls, so it survives idle-connection kills and transaction-pooling PgBouncer.
- **Kafka event source.**
  `KafkaEventSource` reads one JSON event per record from its own topic and consumer group, separate from the request listener.

## New modules and artifacts

| Artifact | Contents |
|----------|----------|
| `notification-routing` | Router, rules, gates, dispatcher, in-memory dispatch store, `DispatchAdminService`, metrics, native hints; in the BOM, **not** pulled by the starter |

`notification-store-jdbc` gains `JdbcDispatchStore` and `JdbcOutboxEventSource`; `notification-kafka` gains `KafkaEventSource`.

## New properties

All under `notification.routing`; the full list with defaults is in the [feature matrix](./FEATURE_MATRIX.md#10-property-reference-every-flag-in-one-place).

| Property | Default | Effect |
|----------|---------|--------|
| `enabled` | `false` | The master switch; nothing of the module runs while off |
| `rules[i].*` | none | `event-type`, `mode` (`live` / `shadow`), `mandatory`, `max-age`, `attributes`, `channels.<channel>.template-id` and `.gates` |
| `channels.<channel>.enabled` / `.max-attempts` | `true` / `5` | Channel switch and attempts per dispatch |
| `events.<type>.enabled` | `true` | Event switch; brackets keep a key exact (`"[ORDER_SHIPPED]"`), and unbracketed keys still match |
| `dispatch.*` | see the matrix | `enabled`, `interval`, `batch-size`, `lease`, `owner`, `caller-id`, `initial-delay`, `multiplier`, `max-delay`, `jitter`, `max-retry-after`, `retention`, `max-entries` |
| `source.jdbc-outbox.*` | `enabled: false` | `table`, `columns.*`, `consumer`, `poll-interval`, `batch-size`, `lease`, `retry-backoff`, `max-retry-backoff`, `max-attempts`, `start-from`, `watermark-delay`, `horizon-column`, `event-id-prefix`, `datasource-bean-name` |
| `source.kafka.*` | `enabled: false` | `topic`, `group-id`, `concurrency`, `retry-backoff`, `max-retry-backoff`, `max-attempts` |

## New metrics

- `notification.routing.events{outcome}`, `notification.routing.decisions{channel,status,gate}`, `notification.dispatch{channel,outcome}` (with Micrometer).
- Per outbox consumer: `notification.routing.outbox.lag`, `.pending`, `.processed`, `.retried`, `.given-up`.

## API additions and compatibility

No type, method or constructor was removed or changed.
Additions, all in `com.lazydevs.notification.api.routing`:

- Events: `NotificationEvent`, `EventSource`, `EventHandler`.
- Routing: `RecipientResolver`, `ResolvedRecipient`, `ChannelGate`, `GateContext`, `GateKind`, `GateResult`, `RoutingRule`, `ChannelRule`, `RoutingMode`, `RoutingRuleSource`.
- Dispatch: `DispatchStore`, `DispatchRecord`, `DispatchStatus`, `DispatchFailure`, `DispatchFilter`.

`JdbcStoreTables` gains `dispatch()`, `outboxCursor()` and `outboxProcessed()`; `JdbcStoreSchema` renders the three new tables.
The dispatcher reads `failureType` and `retryAfter` from `NotificationResponse` (DD-31); no send-path API changed.

## Adopting

1. Add `notification-routing` (and `notification-store-jdbc` for durable dispatch and the outbox source).
2. Create the new tables: `notification_dispatch` and its indexes, and for the outbox source `notification_outbox_cursor` and `notification_outbox_processed`.
   They are in the reference schema (`db/postgresql/notification-store.sql`, `CREATE ... IF NOT EXISTS`, safe to re-run); render them for your prefix and schema with `JdbcStoreSchema`.
   Grant the application role `SELECT, INSERT, UPDATE, DELETE` on them and `SELECT` on your outbox table.
   The outbox source needs PostgreSQL 13 or later.
3. Write a `RecipientResolver` bean, and `ChannelGate` beans for your policies and preferences.
4. Add rules, start new events in `mode: shadow`, compare the `SHADOW` rows with what your existing sender sent, then switch to `live` and remove the direct call in the same release.
5. Keep `notification.idempotency.enabled` on (the default) with a store shared by your replicas, so a dispatch whose lease ran out mid-send is not sent twice, and keep the idempotency `failure-policy` at `RELEASE_ALL` (the default).
   With `KEEP` or `RELEASE_TRANSIENT` a retry cannot resend: the dispatch goes `DEAD` with `IDEMPOTENCY_POLICY_BLOCKS_RETRY`, and the dispatcher logs a WARN at startup.

The outbox source requires each id to be taken by the INSERT that writes it (`DEFAULT nextval`, sequence `CACHE 1`).
With an ORM id pool or a cached sequence, add an `xid8` column with `DEFAULT pg_current_xact_id()` and set `horizon-column`, or rows can be skipped (DD-42).

The outbox source starts after the newest existing row by default (`start-from: latest`), so enabling it on a large table does not send old notifications.
It never deletes from your outbox; keep your own retention job.

## Design

- [DD-41: Event routing](./design-decisions/41-event-routing.md)
- [DD-42: JDBC outbox event source](./design-decisions/42-jdbc-outbox-event-source.md)
- [DD-43: Durable dispatch](./design-decisions/43-durable-dispatch.md)
