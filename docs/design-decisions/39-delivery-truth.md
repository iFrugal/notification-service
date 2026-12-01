# Decision 39: Delivery truth - status view precedence, reported store failures, webhook tenant

## Status: DECIDED

## Context

Three gaps made the delivery side of a notification less trustworthy than its send side.
They are one decision because they share one path: a provider callback becomes a `DeliveryEvent`, the `WebhookDispatcher` hands it to the listeners and the `DeliveryEventStore`, and the status view (DD-33) reads it back.

1. **The status view could move backwards.**
   `NotificationViews.latest` already kept `SENT < DELIVERED < READ` (DD-35), but chose every other status by timestamp alone.
   A `BOUNCED`, `FAILED_AT_PROVIDER` or `COMPLAINED` event stamped after a `DELIVERED` or `READ` replaced it, and the view then showed a delivered message as failed with no `deliveredAt`.
   The view also had no time for the provider's `SENT` callback or for the read receipt, only `deliveryStatusAt` of whichever event won.
   With equal timestamps the winner depended on the order the store returned the events in.
2. **A lost delivery event was invisible.**
   `DeliveryEventStore.add` must never throw (DD-17), so a database outage during a callback was logged and the provider got `200`; the event was gone and the provider had no reason to send it again.
   Some hosts prefer the provider's retry to a silent loss.
3. **Callbacks were stored without a tenant.**
   The dispatcher calls listeners with no tenant bound.
   The JDBC delivery event store writes `TenantContext` into `tenant_id` (DD-17), so every webhook row had `tenant_id = NULL`, and a host under row-level security either could not insert them or could not read them back per tenant.
   `DeliveryEvent` carries no tenant, and the provider does not send one.

## Decision

Everything below is opt-in or keeps the previous answer for the previous inputs, except the status view precedence of section 1, which fixes the view.

### 1. Status view: first times and one precedence

`NotificationView` gains two nullable components, appended after `deliveryStatusAt`:

- `providerSentAt`: the earliest `SENT` delivery event, the time the provider handed the message on.
  It differs from `sentAt`, the time the provider accepted the send request.
- `readAt`: the earliest `READ` delivery event.

`deliveredAt` is still the audit record's own value when set; otherwise, when the reported status is `DELIVERED` or `READ`, it is now the earliest `DELIVERED` event (it was the latest), or the earliest `READ` when no delivered callback came.
The record keeps its 1.3 constructor (23 arguments) next to the canonical one, which fills both new times with `null`; JSON omits them when `null` (`@JsonInclude(NON_NULL)` on the record).

`deliveryStatus` / `deliveryStatusAt` come from one event, chosen by comparing events in this order; the greatest wins:

1. **Tier.**
   `READ` 4, `DELIVERED` 3, a failure (`BOUNCED`, `FAILED_AT_PROVIDER`, `COMPLAINED`) 2, anything else (`SENT`, `UNKNOWN`, a status a later version adds) 1.
2. **Timestamp**, the later one.
3. **Rank within the tier.**
   `BOUNCED` 3, `FAILED_AT_PROVIDER` 2, `COMPLAINED` 1; `SENT` 1, anything else 0.
4. **Provider event id**, the greater string; a missing id counts as the least.
5. **Reason**, the greater string; a missing reason counts as the least.

Events equal on all five differ at most in their attributes, which the view does not show, so the result never depends on the order of the input list.

Consequences of the order:

- Neither a failure nor a late `SENT` replaces `DELIVERED` or `READ`; `READ` before `DELIVERED` stays `READ`.
- A failure replaces `SENT` and `UNKNOWN`, whichever arrived or is stamped later, because a terminal failure is more informative than "handed on".
- Two failures: the later one; at the same instant, the bounce.
- `UNKNOWN` no longer hides a known failure.
  In 1.3 an `UNKNOWN` stamped after a `BOUNCED` was shown; now `BOUNCED` is.

#### Why a failure after a delivery does not win

The view answers "how far did this message get", and a projection that can move backwards is hard to act on: a UI that showed "delivered" would flip to "failed" and a reconciliation job would undo its own work.

- `COMPLAINED` (a spam report) presupposes delivery; reporting it over `DELIVERED` would hide that the message arrived.
- `FAILED_AT_PROVIDER` and `BOUNCED` after a confirmed delivery are, for SMS, WhatsApp and push, either out-of-order callbacks or provider noise.
- For email it can be real: a receiving server can accept a message, which SES reports as a delivery, and bounce it later (an asynchronous bounce).
  The message then did not reach the mailbox.
  We still report `DELIVERED`: the provider did confirm the hand-over, the bounce is kept in the delivery event store with its own timestamp and reason, and it reaches every listener, so a listener that acts on bounces still sees it.
  Applications that must treat a late email bounce as a failure read the events (`DeliveryEventStore.findByProviderMessageId`, or `GET /admin/delivery-events?requestId=...` of DD-18) instead of the single summary status.

### 2. Reported store failures: `addOrThrow`

`DeliveryEventStore` gains a default method and `notification-api` an exception:

```java
default void addOrThrow(DeliveryEvent event) { add(event); }

public class DeliveryEventStoreException extends RuntimeException { ... }
```

- The default delegates to `add`, so a store written before 1.4.0 compiles and keeps its never-throw behaviour.
- The in-memory, Redis and JDBC stores override it: serialisation or backend errors become `DeliveryEventStoreException` with a fixed message ("Failed to record delivery event", "Failed to serialise DeliveryEvent", ...) and the backend exception as cause.
- An event the store already holds is not an error: the JDBC insert keeps `ON CONFLICT (tenant_key, provider_name, provider_event_id) DO NOTHING`.
  The Redis list and the in-memory buffer keep a retried event twice, as `add` always has.
- `add` keeps its contract and is now `addOrThrow` wrapped in a log-and-swallow, so both paths run the same code.

### 3. Webhook tenant

#### SPIs (`notification-api`, package `com.lazydevs.notification.api.delivery`)

```java
@FunctionalInterface
public interface DeliveryEventTenantResolver {
    Optional<String> tenantOf(String providerName, String providerMessageId);
}

public record ProviderMessageTenant(String providerName, String providerMessageId,
                                    String tenantId, Instant createdAt) { }

public interface ProviderMessageTenantStore {
    void record(ProviderMessageTenant mapping);
    Optional<ProviderMessageTenant> find(String providerName, String providerMessageId);
}
```

`ProviderMessageTenant` is channel-agnostic: the key a callback carries, the tenant of the send and when it was recorded.
Expiry belongs to the store (its time to live counted from `createdAt`), not to the record.
A live mapping is never moved to another tenant by a second `record`; an expired one is replaced.

#### Dispatcher

`WebhookDispatcher` gains a constructor with a `DeliveryEventTenantResolver` (nullable) and `failOnListenerError`; the 1.2.2 constructor is kept and means "no resolver, log failures".
For every event the dispatcher asks the resolver, and when it answers a tenant it binds it with `TenantContext.setTenantId` around the listeners, then restores the previous tenant (`reset()` when there was none) in a `finally`.
That is the mechanism the send path already uses: the REST `TenantFilter` and the Kafka listener set `TenantContext`, and `JdbcStoreSupport` reads it.
The `DeliveryEventStore` is one of the listeners (DD-17: the store is a `DeliveryEventListener`), so the store write and every other listener see the same tenant.
No resolver bean, or an empty answer: the listeners run with the calling thread's tenant, exactly as before.

`DeliveryEvent` itself is not changed: it has no tenant component, adding one would change the record's arity and the JSON the Redis store keeps, and every listener can read the bound tenant.
Events a provider publishes while sending (DD-25, `ListenerDeliveryEventPublisher`) already run on the send thread with the sender's tenant, so they need no resolver.

#### Library default (`notification.webhooks.tenant-resolution.enabled`, default `false`)

When enabled:

- `DefaultNotificationService` records a `ProviderMessageTenant` through the `ProviderMessageTenantStore` interface for every send whose response carries a provider name and a provider message id, successful or failed (an `AMBIGUOUS` failure may still be delivered and called back).
  The tenant is the request's tenant after enrichment (request, then `TenantContext`, then `notification.default-tenant`).
  It is recorded right after the provider answered, before the audit outcome; a store error is logged and swallowed, so it never fails a send.
- `StoreDeliveryEventTenantResolver` (core) answers `tenantOf` from the store.
  An application `DeliveryEventTenantResolver` bean replaces it and is used even with the switch off.
- The store follows the store family as a new `StoreFeature.PROVIDER_MESSAGE_TENANTS` (enabled property `notification.webhooks.tenant-resolution.enabled`):
  - `memory`: `InMemoryProviderMessageTenantStore`, a Caffeine cache bounded by `notification.webhooks.tenant-resolution.max-entries` (default 100000), one JVM only;
  - `jdbc`: `JdbcProviderMessageTenantStore`, table `<prefix>provider_message`;
  - `redis`: no store; startup fails with a message naming the options, unless the application declares a `ProviderMessageTenantStore` bean (for example over its own dispatch table).
- `notification.webhooks.tenant-resolution.ttl` (default `PT24H`, the default of `notification.idempotency.ttl`) is how long the shipped stores keep a mapping.
  Read receipts can come days after the send; raise it for chat channels.

The JDBC table, in the reference schema and `JdbcStoreSchema`:

```sql
CREATE TABLE IF NOT EXISTS notification_provider_message (
    provider_name       VARCHAR(128) NOT NULL,
    provider_message_id VARCHAR(512) NOT NULL,
    tenant_id           VARCHAR(255) NOT NULL,
    created_at          TIMESTAMPTZ  NOT NULL,
    expires_at          TIMESTAMPTZ  NOT NULL,
    CONSTRAINT notification_provider_message_pk PRIMARY KEY (provider_name, provider_message_id)
);

CREATE INDEX IF NOT EXISTS notification_provider_message_expires_at_idx ON notification_provider_message (expires_at);
```

`expires_at` is the database's `now()` plus the TTL, database time as in the other JDBC stores.
`record` is `INSERT ... ON CONFLICT (provider_name, provider_message_id) DO NOTHING`, followed, when nothing was inserted, by `UPDATE ... WHERE expires_at <= now()`, so only an expired row is replaced and a live row of any tenant is left alone without an error.
It is deliberately not one `INSERT ... ON CONFLICT DO UPDATE ... WHERE`: under row-level security PostgreSQL may check the `UPDATE` policies against the conflicting row before that `WHERE` (16.16 does, 16.15 did not), which would turn "keep the live row" into an error.
A write the database refuses (an outage, a policy that does not admit the tenant) throws a `DataAccessException`; the send path logs and swallows it.
Expired rows are purged by `JdbcStorePurger` with the other tables.

#### Row-level security

The library cannot know the application's policy.
The lookup runs while a callback is handled, before any tenant is known, so a table under forced row-level security must let the library's role read rows without a tenant.
The module README gives the recipe the integration test runs: `SELECT` for everyone, `INSERT` checked against the session tenant, `UPDATE` only of expired rows and checked against the session tenant, `DELETE` only of expired rows.
The table holds provider names, provider message ids and tenant ids only, no recipient data.

### 4. `notification.webhooks.fail-on-listener-error` (default `false`)

When `true`:

- a `DeliveryEventStore` listener is written with `addOrThrow` instead of `onEvent` / `add`;
- a listener that throws, a store that throws `DeliveryEventStoreException`, or a resolver that throws marks the event as not handled;
- every other listener still runs, then a `2xx` answer of the handler becomes `500` with the fixed body `{"error":"webhook event could not be recorded"}` and no events.
  The details go to the log (exception class and message, redacted with `PiiMasking`, provider name sanitised), never to the provider.
  A handler's own non-`2xx` answer (`400`, `403`) is kept.

The REST `WebhookController` writes the dispatcher's answer as it is, so it answers `500` with that body; an application that mounts the dispatcher itself gets the same `WebhookResponse`.
The provider retries; the stores de-duplicate the retried event by its provider event id (JDBC), which is why running the other listeners first is safe.
A missing tenant is not a failure: a callback for a message sent before tenant resolution was enabled, or after its TTL, must not be retried forever.

## Reasoning

### Why bind `TenantContext` and not stamp the event

The tenant is what the JDBC stores and the host's own listeners already read, and it reaches row-level security through the host's connection setup.
A tenant field on `DeliveryEvent` would reach only listeners written for 1.4.0 and would change the stored JSON.

### Why a store SPI of its own and not the audit record

The audit record (DD-33) has the provider message id, but it is off by default, keyed by tenant and request id, and has no index on the provider message id.
A small dedicated mapping is cheap to write on every send, has the lookup key as its primary key, and an application can back it with a table it already has.

### Why record failed sends too

`AMBIGUOUS` failures (DD-25) are exactly the ones whose callbacks matter: the provider may have sent the message.

### Why `addOrThrow` and not a changed `add` contract

Existing stores and listeners rely on "never throws".
A second method keeps every 1.3 store correct and lets only the opted-in caller see failures.

## Consequences

### Positive

- The view never turns a delivered message into a failed one, and shows when it was handed on, delivered and read.
- A host can choose provider retries over silent loss of delivery events.
- Webhook rows carry the sender's tenant, so tenant isolation and per-tenant queries work for delivery events.

### Negative

- One extra write per send with tenant resolution on.
- A callback that arrives before the mapping is written (the provider answers the send, then calls back faster than the service records the mapping) is handled without a tenant.
- The in-memory store is per instance; multi-instance deployments need the JDBC store or their own.
- A late email bounce is not shown as the view's status (section 1); it is in the events.
- `fail-on-listener-error` turns a store outage into provider retries; the provider's retry budget then decides whether the event is eventually stored.

## Testing

- `NotificationViewsTest`: the precedence table, full ties, and independence from input order.
- `DefaultNotificationServiceStatusViewTest`: out-of-order events (read before delivered, failure after read and after delivered, complaint before any delivery), first times.
- `NotificationViewDeliveryTimesTest`: the 1.3 constructor and the JSON of the new fields.
- `DeliveryEventStoreDefaultsTest`, `InMemoryDeliveryEventStoreTest`, `RedisDeliveryEventStoreFailureTest`, `RedisDeliveryEventStoreIntegrationTest`, `JdbcDeliveryEventStoreIT`: `addOrThrow` succeeds, a duplicate is not an error, a failing backend throws from `addOrThrow` and not from `add`.
- `WebhookDispatcherTenantAndFailureTest`: tenant bound per event and restored, unknown message, no resolver, `addOrThrow` in fail mode, `500` with a generic body, resolver failure, non-`2xx` kept.
- `WebhookControllerRoutingTest`: the REST answer is `500` with the generic body.
- `DefaultNotificationServiceProviderMessageTenantTest`: what is recorded, a failing store never fails a send, send then callback runs listeners in the sender's tenant.
- `InMemoryProviderMessageTenantStoreTest`, `JdbcProviderMessageTenantStoreIT` (including the row-level security recipe as a non-owner role under `FORCE ROW LEVEL SECURITY`), `JdbcStoreSchemaTest`.
- `WebhookTenantResolutionAutoConfigurationTest`: wiring per store family, the Redis failure, application beans.

## Related Decisions

- [16-webhook-delivery-callbacks.md](./16-webhook-delivery-callbacks.md) - webhook surface and listener SPI
- [17-delivery-event-store.md](./17-delivery-event-store.md) - the store and its never-throw `add`
- [25-ambiguous-failures-retry-after-provider-events.md](./25-ambiguous-failures-retry-after-provider-events.md) - provider-originated events
- [33-status-view.md](./33-status-view.md) - the view this changes
- [35-whatsapp-channel-and-meta-provider.md](./35-whatsapp-channel-and-meta-provider.md) - `SENT` and `READ`
- [36-webhook-handler-spi.md](./36-webhook-handler-spi.md) - the dispatcher
