# notification-service 1.4.0

1.4.0 builds on 1.3.1: everything in the [1.3.1 release notes](./RELEASE_NOTES_1.3.1.md) applies.
It makes the delivery side of a notification more truthful (DD-39) and lets a rate-limit band refill per whole window (DD-40).
Apart from the status view rules listed under "Behaviour changes", nothing behaves differently unless you enable one of the new properties.

## Highlights

- **Interval refill per rate-limit band.**
  `refill: interval` on a band (or on a single-band rule) gives the band's tokens back all at once when a whole period has passed, the way many provider quotas reset per window; `greedy`, the default, keeps spreading them over the period (DD-40).
  Both the in-memory and the Redis limiter support it.
- **A status view that never moves backwards.**
  A bounce, provider failure or complaint that arrives after `DELIVERED` or `READ` no longer replaces it, the reported status no longer depends on the order events are stored in, and the view gains `providerSentAt` and `readAt`, the first time the provider reported the message as handed on and as read (DD-39).
- **Delivery event store failures can be reported.**
  `DeliveryEventStore.addOrThrow(event)` throws `DeliveryEventStoreException` when the event could not be recorded; `add` keeps its never-throw contract.
  A duplicate event is not an error.
- **Webhooks in the sender's tenant.**
  With `notification.webhooks.tenant-resolution.enabled=true` every send records which tenant its provider message id belongs to, and a delivery callback for that message is stored and handed to listeners with that tenant bound as the current `TenantContext` tenant.
  An application can supply its own `DeliveryEventTenantResolver` or `ProviderMessageTenantStore`, for example over its own dispatch table.
- **Provider retries instead of silent loss.**
  With `notification.webhooks.fail-on-listener-error=true` a callback whose event could not be stored (or a listener that threw) is answered with HTTP 500 and a generic body, so the provider retries it.

## New properties

| Property | Default | Effect |
|----------|---------|--------|
| `notification.rate-limit.<rule>.refill` | `greedy` | `greedy` or `interval` for the single-band form of a rule; exclusive with `bandwidths` (DD-40) |
| `notification.rate-limit.<rule>.bandwidths[i].refill` | `greedy` | `greedy` or `interval` per band (DD-40) |
| `notification.webhooks.tenant-resolution.enabled` | `false` | Record the tenant of every provider message on send and bind it while its callbacks are handled (DD-39) |
| `notification.webhooks.tenant-resolution.ttl` | `PT24H` | How long the shipped stores keep a provider message's tenant (the `notification.idempotency.ttl` default); must be positive |
| `notification.webhooks.tenant-resolution.max-entries` | `100000` | Bound of the in-memory store; ignored by JDBC |
| `notification.webhooks.fail-on-listener-error` | `false` | Answer a callback with HTTP 500 when its event could not be handled; the store is written with `addOrThrow` |

`<rule>` is `default-rule`, `by-channel.<channel>` or `overrides[i]`.
With every new property at its default, the rate limiter, the delivery event stores, the webhook dispatcher and the send path behave as in 1.3.1.

## Behaviour changes

These apply by default, and only to `NotificationService.find` / `findByIdempotencyKey` (the status view of DD-33) when delivery events are kept:

- **default: A failure no longer replaces a delivery.**
  `BOUNCED`, `FAILED_AT_PROVIDER` and `COMPLAINED` are reported as `deliveryStatus` only when no `DELIVERED` or `READ` event exists for the message, whatever their timestamps.
  In 1.3 a failure stamped after the delivery was reported.
  For email this includes an asynchronous bounce after a delivery; the bounce stays in the delivery event store and reaches every listener (see DD-39 for why).
- **default: A failure wins over `SENT` and `UNKNOWN` regardless of their timestamps.**
  In 1.3 a `SENT` or `UNKNOWN` stamped after a failure was reported.
- **default: Ties are deterministic.**
  Events with the same timestamp are ordered by a fixed rank (`BOUNCED` over `FAILED_AT_PROVIDER` over `COMPLAINED`; `SENT` over `UNKNOWN`), then by provider event id, then by reason; in 1.3 the store's order decided.
- **default: `deliveredAt` without an audit value is the earliest `DELIVERED` event** (the earliest `READ` when no delivered callback came); in 1.3 it was the latest `DELIVERED` event.
- **default: The view's JSON gains `providerSentAt` and `readAt`** when such events exist; both are omitted when `null`.

Log lines that changed wording, in case you match on them:

- the WARN for a listener that throws during a webhook now names the event's status and provider: `DeliveryEventListener <class> threw on a <status> event from <provider>, continuing: ...`;
- the startup INFO of the dispatcher also says whether tenant resolution and fail-on-listener-error are on;
- the in-memory, Redis and JDBC delivery event stores log a swallowed failure as `<message>; swallowing: <cause>`.

## API additions and compatibility

No type, method or constructor was removed.
Every previous constructor of a changed type is kept:

- **`NotificationView`** gains two components at the end, `providerSentAt` and `readAt`.
  The 23-argument 1.3 constructor is kept and fills both with `null`, so code that constructs the view compiles unchanged; a record pattern that deconstructs `NotificationView(...)` with 23 components no longer compiles.
- **`NotificationServiceExtensions`** gains the component `providerMessageTenants` and `withProviderMessageTenants(store)`; the 7-argument 1.2.3 constructor is kept, and a 7-component record pattern no longer compiles.
- **`NotificationProperties.RateLimitBandwidth`** gains `refill`; the Lombok all-arguments constructor is replaced by the same 3-argument constructor (greedy) and a new 4-argument one.
  `equals` / `hashCode` include `refill`.
- **`WebhookDispatcher`** gains a 5-argument constructor (`tenantResolver`, `failOnListenerError`); the 3-argument one is kept.
- **`NotificationCoreAutoConfiguration.webhookDispatcher(...)` and `defaultNotificationService(...)`** take extra parameters; they are Spring factory methods, not meant to be called directly.

Additions:

- `NotificationProperties.RateLimitRefill` (`GREEDY`, `INTERVAL`); `RateLimitRule.refill`, `RateLimitBandwidth.refill`.
- `DeliveryEventStore.addOrThrow(DeliveryEvent)` (default method delegating to `add`) and `DeliveryEventStoreException` (unchecked), both in `com.lazydevs.notification.api.delivery`.
  `InMemoryDeliveryEventStore`, `RedisDeliveryEventStore` and `JdbcDeliveryEventStore` override `addOrThrow`.
- `DeliveryEventTenantResolver`, `ProviderMessageTenant` (record: `providerName`, `providerMessageId`, `tenantId`, `createdAt`) and `ProviderMessageTenantStore` in `com.lazydevs.notification.api.delivery`.
- `InMemoryProviderMessageTenantStore` and `StoreDeliveryEventTenantResolver` (notification-core), `JdbcProviderMessageTenantStore` (notification-store-jdbc), each registered `@ConditionalOnMissingBean`.
- `StoreFeature.PROVIDER_MESSAGE_TENANTS`; `JdbcStoreTables.providerMessage()`; `NotificationProperties.WebhookProperties.failOnListenerError` and `tenantResolution`.

## Adopting the opt-in features

- **Interval refill:** set `refill: interval` on the bands that model a provider window.
  A Redis bucket keeps the configuration it was created with while it receives traffic; delete `<prefix>:ratelimit:*` and `<prefix>:ratelimit-shared:*` to apply a changed rule at once (DD-40).
- **Tenant resolution with `store.type: jdbc`:** create the new table and index before enabling it; they are in the reference schema (`db/postgresql/notification-store.sql`, `CREATE ... IF NOT EXISTS`, so re-running the script is safe):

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

  Adjust the names to your `table-prefix` and `schema`, or render them with `JdbcStoreSchema`.
  Grant the application role `SELECT, INSERT, UPDATE, DELETE` on it.
  Under row-level security the lookup runs without a tenant: your policy must let the role read the table without one (the module README has a tested recipe).
- **Tenant resolution with `store.type: redis`:** there is no Redis store; startup fails unless you declare a `ProviderMessageTenantStore` bean.
- **Tenant resolution with `store.type: memory`:** the mappings live in one JVM; a callback that reaches another instance is handled without a tenant.
- **Fail on listener error:** make sure every listener of your own tolerates a retried event (de-duplicate on `providerEventId`); the shipped JDBC store already does.
- **Native image:** nothing to add; the new types are not created reflectively and the new properties bind through the existing `NotificationProperties` metadata.

## Design

- [DD-39: Delivery truth - status view precedence, reported store failures, webhook tenant](./design-decisions/39-delivery-truth.md)
- [DD-40: Interval refill per rate-limit band](./design-decisions/40-interval-refill-per-band.md)
