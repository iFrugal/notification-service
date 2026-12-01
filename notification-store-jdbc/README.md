# notification-store-jdbc

PostgreSQL-backed implementations of notification-service SPIs, written as plain SQL over Spring's `JdbcClient`:

| SPI | Implementation |
|---|---|
| `IdempotencyStore` | `JdbcIdempotencyStore` |
| `DeadLetterStore` | `JdbcDeadLetterStore` |
| `DeliveryEventStore` (also a `DeliveryEventListener`) | `JdbcDeliveryEventStore` |
| `NotificationAuditStore` (since 1.2.1, the status view) | `JdbcNotificationAuditStore` |
| `PushDeviceRegistry` (since 1.2.3, `notification.push.devices.enabled=true`, DD-37) | `JdbcPushDeviceRegistry` |
| `TemplateStore` and `TemplateChangeFeed` (since 1.3.0, see [Template store](#template-store)) | `JdbcTemplateStore`, `JdbcTemplateChangeFeed` |

There is no ORM, no JPA or Hibernate, and no migration tool.
The library never executes DDL and never needs a superuser, a table owner, or `BYPASSRLS`: every statement is plain DML on the configured tables.

Rate limiting is out of scope for this module.
`RateLimiter` stays on the in-memory Bucket4j limiter or on `RedisRateLimiter` from `notification-redis`.

## Usage

Add the module next to the starter.
The host application supplies the `DataSource` and the JDBC driver; the module does not depend on a driver.

```xml
<dependency>
  <groupId>com.github.ifrugal</groupId>
  <artifactId>notification-store-jdbc</artifactId>
</dependency>
<dependency>
  <groupId>org.postgresql</groupId>
  <artifactId>postgresql</artifactId>
</dependency>
```

Select the JDBC stores and turn on the features you use:

```yaml
notification:
  store:
    type: jdbc
  idempotency:
    enabled: true          # default
    ttl: PT24H             # default; drives expires_at of idempotency rows
  dead-letter:
    enabled: true
    max-entries: 1000      # default; bound of DeadLetterStore.snapshot()
  delivery-events:
    enabled: true
    max-entries: 5000      # default; bound of snapshot() and findByProviderMessageId()
  audit:
    enabled: true          # since 1.2.1: audit rows behind NotificationService.find(...)
    retention-days: 90     # default; drives expires_at of audit rows
  webhooks:
    tenant-resolution:
      enabled: true        # since 1.4.0: provider_message rows, read when a callback arrives
      ttl: PT24H           # default; drives expires_at of provider_message rows
```

`JdbcStoreAutoConfiguration` activates only with `notification.store.type=jdbc` and `JdbcClient` on the classpath.
Each store also requires its usual feature flag (`notification.idempotency.enabled`, which defaults to on; `notification.dead-letter.enabled`; `notification.delivery-events.enabled`; `notification.audit.enabled`; `notification.webhooks.tenant-resolution.enabled`) and backs off when the application defines its own bean of that SPI.
The auto-configuration runs before the core in-memory defaults, so those back off when a JDBC store is registered.

## Properties

| Property | Default | Meaning |
|---|---|---|
| `notification.store.jdbc.schema` | none | Schema that holds the tables. Unset uses the connection's search path. |
| `notification.store.jdbc.table-prefix` | `notification_` | Prefix for every table, constraint and index name. |
| `notification.store.jdbc.datasource-bean-name` | none | DataSource bean to use. Unset picks the single, or `@Primary`, DataSource. |
| `notification.store.jdbc.dialect` | `POSTGRESQL` | SQL dialect. Only PostgreSQL is implemented. |
| `notification.store.jdbc.dead-letter-retention` | `P30D` | Lifetime of a dead-letter row. |
| `notification.store.jdbc.delivery-event-retention` | `P30D` | Lifetime of a delivery-event row. |
| `notification.store.jdbc.purge.enabled` | `false` | Run the module's own scheduled purge of expired rows. |
| `notification.store.jdbc.purge.interval` | `PT1H` | Delay between purge runs. |
| `notification.store.jdbc.purge.batch-size` | `1000` | Maximum rows deleted per purge statement. |

The schema and prefix are interpolated into SQL, so they must be plain identifiers (`[A-Za-z_][A-Za-z0-9_]*`); anything else fails startup.
If the application has several DataSources and none is `@Primary`, startup fails and names `datasource-bean-name`.

## Schema and migrations

The host runs the migrations.
The reference DDL ships in the jar as `db/postgresql/notification-store.sql` (default prefix, no schema qualifier) and is reproduced below.
It needs PostgreSQL 12 or later for the stored generated `tenant_key` columns.
Copy it into your Flyway, Liquibase or other migration, or render it for your own prefix and schema:

```java
String ddl = JdbcStoreSchema.postgresql(new JdbcStoreTables("notify", "ns_")).ddl();
```

```sql
-- notification-store-jdbc reference schema (PostgreSQL 12+).
-- The library never runs DDL: apply this with your own migration tool.
-- Regenerate for another prefix or schema with
-- JdbcStoreSchema.postgresql(new JdbcStoreTables(schema, prefix)).ddl().

CREATE TABLE IF NOT EXISTS notification_idempotency (
    tenant_id       VARCHAR(255),
    tenant_key      VARCHAR(255) GENERATED ALWAYS AS (COALESCE(tenant_id, '')) STORED,
    caller_id       VARCHAR(255),
    caller_key      VARCHAR(255) GENERATED ALWAYS AS (COALESCE(caller_id, '')) STORED,
    idem_key        VARCHAR(255) NOT NULL,
    notification_id VARCHAR(255) NOT NULL,
    status          VARCHAR(16)  NOT NULL,
    response        TEXT,
    fingerprint     VARCHAR(64),
    created_at      TIMESTAMPTZ  NOT NULL,
    recorded_at     TIMESTAMPTZ  NOT NULL,
    expires_at      TIMESTAMPTZ  NOT NULL,
    CONSTRAINT notification_idempotency_pk PRIMARY KEY (tenant_key, caller_key, idem_key)
);

CREATE INDEX IF NOT EXISTS notification_idempotency_expires_at_idx ON notification_idempotency (expires_at);

CREATE TABLE IF NOT EXISTS notification_dead_letter (
    id            BIGINT       GENERATED ALWAYS AS IDENTITY,
    tenant_id     VARCHAR(255),
    tenant_key    VARCHAR(255) GENERATED ALWAYS AS (COALESCE(tenant_id, '')) STORED,
    request_id    VARCHAR(255) NOT NULL,
    provider_name VARCHAR(128),
    status        VARCHAR(16)  NOT NULL,
    failure_type  VARCHAR(16)  NOT NULL,
    attempts      INTEGER      NOT NULL,
    failed_at     TIMESTAMPTZ  NOT NULL,
    request       TEXT         NOT NULL,
    response      TEXT         NOT NULL,
    claimed_until TIMESTAMPTZ,
    created_at    TIMESTAMPTZ  NOT NULL,
    expires_at    TIMESTAMPTZ  NOT NULL,
    CONSTRAINT notification_dead_letter_pk PRIMARY KEY (id),
    CONSTRAINT notification_dead_letter_request_uq UNIQUE (tenant_key, request_id)
);

CREATE INDEX IF NOT EXISTS notification_dead_letter_tenant_created_idx ON notification_dead_letter (tenant_key, created_at);

CREATE INDEX IF NOT EXISTS notification_dead_letter_created_at_idx ON notification_dead_letter (created_at);

CREATE INDEX IF NOT EXISTS notification_dead_letter_expires_at_idx ON notification_dead_letter (expires_at);

CREATE TABLE IF NOT EXISTS notification_delivery_event (
    id                  BIGINT       GENERATED ALWAYS AS IDENTITY,
    tenant_id           VARCHAR(255),
    tenant_key          VARCHAR(255) GENERATED ALWAYS AS (COALESCE(tenant_id, '')) STORED,
    provider_name       VARCHAR(128) NOT NULL,
    provider_message_id VARCHAR(512) NOT NULL,
    provider_event_id   VARCHAR(512),
    status              VARCHAR(32)  NOT NULL,
    reason              TEXT,
    event_timestamp     TIMESTAMPTZ  NOT NULL,
    attributes          TEXT         NOT NULL,
    created_at          TIMESTAMPTZ  NOT NULL,
    expires_at          TIMESTAMPTZ  NOT NULL,
    CONSTRAINT notification_delivery_event_pk PRIMARY KEY (id),
    CONSTRAINT notification_delivery_event_event_uq UNIQUE (tenant_key, provider_name, provider_event_id)
);

CREATE INDEX IF NOT EXISTS notification_delivery_event_message_idx ON notification_delivery_event (provider_name, provider_message_id);

CREATE INDEX IF NOT EXISTS notification_delivery_event_created_at_idx ON notification_delivery_event (created_at);

CREATE INDEX IF NOT EXISTS notification_delivery_event_expires_at_idx ON notification_delivery_event (expires_at);

CREATE TABLE IF NOT EXISTS notification_audit (
    id                  BIGINT       GENERATED ALWAYS AS IDENTITY,
    tenant_id           VARCHAR(255),
    tenant_key          VARCHAR(255) GENERATED ALWAYS AS (COALESCE(tenant_id, '')) STORED,
    request_id          VARCHAR(255) NOT NULL,
    correlation_id      VARCHAR(255),
    caller_id           VARCHAR(255),
    caller_key          VARCHAR(255) GENERATED ALWAYS AS (COALESCE(caller_id, '')) STORED,
    idem_key            VARCHAR(255),
    replay_of           VARCHAR(255),
    notification_type   VARCHAR(255),
    channel             VARCHAR(32),
    provider            VARCHAR(128),
    template_id         VARCHAR(255),
    recipient_summary   TEXT,
    recipient_count     INTEGER,
    status              VARCHAR(32)  NOT NULL,
    failure_type        VARCHAR(32),
    provider_message_id VARCHAR(512),
    error_code          VARCHAR(255),
    error_message       TEXT,
    metadata            TEXT,
    received_at         TIMESTAMPTZ  NOT NULL,
    processed_at        TIMESTAMPTZ,
    sent_at             TIMESTAMPTZ,
    delivered_at        TIMESTAMPTZ,
    failed_at           TIMESTAMPTZ,
    updated_at          TIMESTAMPTZ  NOT NULL,
    created_at          TIMESTAMPTZ  NOT NULL,
    expires_at          TIMESTAMPTZ  NOT NULL,
    CONSTRAINT notification_audit_pk PRIMARY KEY (id),
    CONSTRAINT notification_audit_request_uq UNIQUE (tenant_key, request_id)
);

CREATE INDEX IF NOT EXISTS notification_audit_idem_key_idx ON notification_audit (tenant_key, caller_key, idem_key, received_at) WHERE idem_key IS NOT NULL;

CREATE INDEX IF NOT EXISTS notification_audit_tenant_received_idx ON notification_audit (tenant_key, received_at);

CREATE INDEX IF NOT EXISTS notification_audit_expires_at_idx ON notification_audit (expires_at);

CREATE TABLE IF NOT EXISTS notification_push_device (
    id              BIGINT        GENERATED ALWAYS AS IDENTITY,
    tenant_id       VARCHAR(255),
    tenant_key      VARCHAR(255)  GENERATED ALWAYS AS (COALESCE(tenant_id, '')) STORED,
    user_id         VARCHAR(255)  NOT NULL,
    installation_id VARCHAR(255)  NOT NULL,
    app_id          VARCHAR(255),
    platform        VARCHAR(16)   NOT NULL,
    token           VARCHAR(4096) NOT NULL,
    token_hash      VARCHAR(32)   NOT NULL,
    token_sha256    CHAR(64)      NOT NULL,
    locale          VARCHAR(35),
    timezone        VARCHAR(64),
    attributes      TEXT          NOT NULL,
    created_at      TIMESTAMPTZ   NOT NULL,
    last_seen_at    TIMESTAMPTZ   NOT NULL,
    expires_at      TIMESTAMPTZ   NOT NULL,
    CONSTRAINT notification_push_device_pk PRIMARY KEY (id),
    CONSTRAINT notification_push_device_installation_uq UNIQUE (tenant_key, user_id, installation_id),
    CONSTRAINT notification_push_device_token_uq UNIQUE (tenant_key, token_sha256)
);

CREATE INDEX IF NOT EXISTS notification_push_device_user_seen_idx ON notification_push_device (tenant_key, user_id, last_seen_at);

CREATE INDEX IF NOT EXISTS notification_push_device_token_hash_idx ON notification_push_device (tenant_key, token_hash);

CREATE INDEX IF NOT EXISTS notification_push_device_expires_at_idx ON notification_push_device (expires_at);

CREATE TABLE IF NOT EXISTS notification_template_version (
    id              BIGINT       GENERATED ALWAYS AS IDENTITY,
    tenant_id       VARCHAR(255),
    tenant_key      VARCHAR(255) GENERATED ALWAYS AS (COALESCE(tenant_id, '')) STORED,
    channel         VARCHAR(32)  NOT NULL,
    template_id     VARCHAR(128) NOT NULL,
    locale          VARCHAR(128) NOT NULL DEFAULT '',
    version         INTEGER      NOT NULL,
    status          VARCHAR(16)  NOT NULL,
    content_type    VARCHAR(16)  NOT NULL,
    content         TEXT         NOT NULL,
    sample_model    TEXT,
    revision        BIGINT       NOT NULL,
    created_by      VARCHAR(255) NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL,
    updated_by      VARCHAR(255) NOT NULL,
    updated_at      TIMESTAMPTZ  NOT NULL,
    published_by    VARCHAR(255),
    published_at    TIMESTAMPTZ,
    note            TEXT,
    provider_status VARCHAR(16),
    provider_ref    VARCHAR(512),
    provider_reason TEXT,
    CONSTRAINT notification_template_version_pk PRIMARY KEY (id),
    CONSTRAINT notification_template_version_uq UNIQUE (tenant_key, channel, template_id, locale, version),
    CONSTRAINT notification_template_version_status_ck
        CHECK (status IN ('DRAFT', 'PUBLISHED', 'SUPERSEDED', 'ARCHIVED'))
);

CREATE UNIQUE INDEX IF NOT EXISTS notification_template_version_published_uq ON notification_template_version (tenant_key, channel, template_id, locale) WHERE status = 'PUBLISHED';

CREATE UNIQUE INDEX IF NOT EXISTS notification_template_version_draft_uq ON notification_template_version (tenant_key, channel, template_id, locale) WHERE status = 'DRAFT';

CREATE TABLE IF NOT EXISTS notification_template_event (
    id          BIGINT       GENERATED ALWAYS AS IDENTITY,
    tenant_id   VARCHAR(255),
    tenant_key  VARCHAR(255) GENERATED ALWAYS AS (COALESCE(tenant_id, '')) STORED,
    channel     VARCHAR(32)  NOT NULL,
    template_id VARCHAR(128) NOT NULL,
    locale      VARCHAR(128) NOT NULL DEFAULT '',
    action      VARCHAR(32)  NOT NULL,
    version     INTEGER,
    actor       VARCHAR(255) NOT NULL,
    occurred_at TIMESTAMPTZ  NOT NULL,
    note        TEXT,
    CONSTRAINT notification_template_event_pk PRIMARY KEY (id)
);

CREATE INDEX IF NOT EXISTS notification_template_event_key_idx ON notification_template_event (tenant_key, channel, template_id, locale, id);

CREATE TABLE IF NOT EXISTS notification_provider_message (
    provider_name       VARCHAR(128) NOT NULL,
    provider_message_id VARCHAR(512) NOT NULL,
    tenant_id           VARCHAR(255) NOT NULL,
    created_at          TIMESTAMPTZ  NOT NULL,
    expires_at          TIMESTAMPTZ  NOT NULL,
    CONSTRAINT notification_provider_message_pk PRIMARY KEY (provider_name, provider_message_id)
);

CREATE INDEX IF NOT EXISTS notification_provider_message_expires_at_idx ON notification_provider_message (expires_at);

CREATE TABLE IF NOT EXISTS notification_dispatch (
    id                  VARCHAR(64)  NOT NULL,
    tenant_id           VARCHAR(255),
    tenant_key          VARCHAR(255) GENERATED ALWAYS AS (COALESCE(tenant_id, '')) STORED,
    event_id            VARCHAR(255) NOT NULL,
    event_type          VARCHAR(255) NOT NULL,
    channel             VARCHAR(32)  NOT NULL,
    recipient_key       VARCHAR(255) NOT NULL,
    recipient           TEXT,
    template_id         VARCHAR(255),
    model               TEXT         NOT NULL,
    locale              VARCHAR(35),
    status              VARCHAR(16)  NOT NULL,
    skip_reason         TEXT,
    attempts            INTEGER      NOT NULL DEFAULT 0,
    next_attempt_at     TIMESTAMPTZ,
    lease_owner         VARCHAR(255),
    lease_until         TIMESTAMPTZ,
    last_failure_type   VARCHAR(16),
    last_error          TEXT,
    provider_message_id VARCHAR(512),
    occurred_at         TIMESTAMPTZ  NOT NULL,
    expires_at          TIMESTAMPTZ,
    created_at          TIMESTAMPTZ  NOT NULL,
    updated_at          TIMESTAMPTZ  NOT NULL,
    CONSTRAINT notification_dispatch_pk PRIMARY KEY (id),
    CONSTRAINT notification_dispatch_key_uq UNIQUE (event_id, channel, recipient_key)
);

CREATE INDEX IF NOT EXISTS notification_dispatch_due_idx ON notification_dispatch (next_attempt_at) WHERE status = 'PENDING';

CREATE INDEX IF NOT EXISTS notification_dispatch_tenant_created_idx ON notification_dispatch (tenant_key, created_at);

CREATE INDEX IF NOT EXISTS notification_dispatch_status_created_idx ON notification_dispatch (status, created_at);

CREATE INDEX IF NOT EXISTS notification_dispatch_updated_at_idx ON notification_dispatch (updated_at);

CREATE TABLE IF NOT EXISTS notification_outbox_cursor (
    consumer      VARCHAR(255) NOT NULL,
    low_watermark BIGINT       NOT NULL,
    lease_owner   VARCHAR(255),
    lease_until   TIMESTAMPTZ,
    updated_at    TIMESTAMPTZ  NOT NULL,
    CONSTRAINT notification_outbox_cursor_pk PRIMARY KEY (consumer)
);

CREATE TABLE IF NOT EXISTS notification_outbox_processed (
    consumer        VARCHAR(255) NOT NULL,
    outbox_id       BIGINT       NOT NULL,
    processed_at    TIMESTAMPTZ,
    attempts        INTEGER      NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ,
    last_error      TEXT,
    CONSTRAINT notification_outbox_processed_pk PRIMARY KEY (consumer, outbox_id)
);
```

The tables are:

- `idempotency`: one row per `(tenant, caller, idempotency key)`, with the cached `NotificationResponse` as JSON.
- `dead_letter`: one row per `(tenant, request id)`, with the request and the response as JSON and a `claimed_until` lease column.
- `delivery_event`: one row per webhook event, de-duplicated on `(tenant, provider, provider event id)`, with the provider attributes as JSON.
- `audit` (since 1.2.1): one row per `(tenant, request id)` with the send's lifecycle (status, failure type, error code, scrubbed error message, provider message id, timestamps), the caller's metadata as JSON, a masked recipient summary and a recipient count; never a recipient address.
  It is indexed for lookups by request id and by `(tenant, caller, idempotency key)`; `status` and `failure_type` are plain text without a check constraint, so later statuses need no migration.
- `provider_message` (since 1.4.0): one row per `(provider name, provider message id)` with the tenant of the send, written when `notification.webhooks.tenant-resolution.enabled=true` and read when a delivery callback arrives (DD-39).
  It holds no recipient data; rows expire `notification.webhooks.tenant-resolution.ttl` (default `PT24H`) after the send.

Fields that are queried (tenant, request id, idempotency key, provider name, provider message id, status, attempts, timestamps, lease) are real, indexed columns.
Payloads are JSON in `TEXT` columns.

### Storage format

The stores always serialise with their own module-owned Jackson `ObjectMapper`, never the application's bean.
It registers `JavaTimeModule`, writes dates as ISO-8601 strings, and ignores unknown properties on read.
Since 1.1.2 an unknown `FailureType` or `DeliveryStatus` constant, in a JSON payload or in the `failure_type` and `status` columns, reads as `UNKNOWN`.
The idempotency table never stores the raw `errorMessage` of a `FAILED` or `REJECTED` response.
By default it stores no message, as in 1.2.x; with `notification.idempotency.store-scrubbed-error-message=true` (since 1.2.1) it stores the message after `MessageScrubber` (by default email addresses become `[email]` and phone numbers `[phone]`), so a failure kept and replayed under `failure-policy=RELEASE_TRANSIENT` still says what went wrong.
This keeps the stored JSON stable when the host changes its own Jackson configuration, and lets rows written by a newer library version still be read.

### Upgrading from 1.2.x

1.2.1 adds one optional, nullable column to the idempotency table: `fingerprint`, the SHA-256 of the request that claimed the key (DD-32).
A 1.2.x table without it keeps working: the store probes for the column at startup (with the configured schema and prefix), logs one WARN with the statement below and stores no fingerprints.
With `notification.idempotency.reject-key-reuse=true` a missing column fails startup with the same statement, because the check could never fire.
Add it when convenient, adjusting the table name to your prefix and schema:

```sql
ALTER TABLE notification_idempotency ADD COLUMN IF NOT EXISTS fingerprint VARCHAR(64);
```

With `notification.audit.enabled=true`, also create the new `notification_audit` table and its three indexes, as in the reference schema above (the statements are `CREATE ... IF NOT EXISTS`, so re-running the whole reference script is safe).
Without it, the audit table is not used and need not exist.

### Upgrading to 1.4.0

1.4.0 adds one table, `notification_provider_message`, and its `expires_at` index.
Create them before setting `notification.webhooks.tenant-resolution.enabled=true`; without that switch the table is not used and need not exist.
No existing table changes.

### Upgrading to 1.5.0

1.5.0 adds three tables for event routing (DD-41 to DD-43), each with `CREATE ... IF NOT EXISTS` in the reference schema:

- `notification_dispatch` and its four indexes, used when `notification.routing.enabled=true` and `notification.store.type=jdbc`;
- `notification_outbox_cursor` and `notification_outbox_processed`, used when `notification.routing.source.jdbc-outbox.enabled=true`.

Without those switches the tables are not used and need not exist.
No existing table changes.

The statement is additive and safe while 1.2.x is still running: 1.2.x neither reads nor writes the column.
Rows written before the upgrade have no fingerprint, and the service never compares a missing fingerprint, so `reject-key-reuse` cannot refuse them.

## Grants and row-level security

The application role needs only these grants:

```sql
GRANT SELECT, INSERT, UPDATE, DELETE
  ON notification_idempotency, notification_dead_letter, notification_delivery_event, notification_audit,
     notification_push_device, notification_provider_message
  TO notification_app;
```

With a custom `notification.store.jdbc.schema`, also grant `USAGE` on that schema.
Identity columns need no separate sequence grant.

Every table has a nullable `tenant_id` column, so a tenant-isolation policy is straightforward.
For example, with the tenant applied per connection or transaction through `SET app.tenant = '...'`:

```sql
ALTER TABLE notification_dead_letter ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON notification_dead_letter
  USING (tenant_id = current_setting('app.tenant', true))
  WITH CHECK (tenant_id = current_setting('app.tenant', true));
```

`JdbcStoreRlsIT` runs every store as a non-owner role without `BYPASSRLS` under exactly this policy, on all five tables.
Each tenant sees and changes only its own rows, and a write for another tenant is refused by the policy.

How `tenant_id` is filled:

- Idempotency rows use `IdempotencyKey.tenantId()`.
- Dead-letter rows use the request's tenant when it has one, else the current `TenantContext` tenant, else `NULL`.
- Delivery-event rows use the current `TenantContext` tenant, else `NULL`, because delivery events carry no tenant of their own.
- Audit rows use the request's tenant (after the service has applied its default tenant).
- Push devices use the registration's own `tenantId` when it names one, else the current `TenantContext` tenant, else `NULL` (the pool scope); every other registry operation works in the `TenantContext` scope.
  An application that keeps devices per person rather than per organisation leaves `TenantContext` unset around registry calls and sends, and its policy must then admit `tenant_id IS NULL` rows for the roles that manage devices.

- Delivery-event rows written while a webhook is handled get the sender's tenant when `notification.webhooks.tenant-resolution.enabled=true` (since 1.4.0): the dispatcher binds it as the `TenantContext` tenant from `provider_message`.
- Provider message rows use the request's tenant (after the service has applied its default tenant); the column is `NOT NULL`.

Under row-level security the session tenant must match the tenant written, otherwise the insert is refused.
The dead-letter and delivery-event stores log and swallow that failure, as their SPIs require; the idempotency store lets it propagate; the audit store lets it propagate to the core audit service, which logs and swallows it so the send itself never fails.
`JdbcDeliveryEventStore.addOrThrow` (since 1.4.0) reports it as `DeliveryEventStoreException` instead; the webhook dispatcher calls it with `notification.webhooks.fail-on-listener-error=true`, so the provider gets HTTP 500 and retries.
A provider retry of an event already stored is not an error.
The provider message store lets a failed insert propagate to the send path, which logs and swallows it.

### Provider messages under row-level security (since 1.4.0)

A delivery callback carries no tenant, so the `provider_message` lookup runs before any tenant is bound.
The library cannot know your policy; with row-level security on this table, the role must be able to read it without a tenant.
`JdbcProviderMessageTenantStoreIT` runs this recipe as a non-owner role under `FORCE ROW LEVEL SECURITY`:

```sql
ALTER TABLE notification_provider_message ENABLE ROW LEVEL SECURITY;
-- The callback lookup: any row, no tenant needed. The table holds no recipient data.
CREATE POLICY provider_message_lookup ON notification_provider_message FOR SELECT USING (true);
-- The send path writes its own tenant only.
CREATE POLICY provider_message_insert ON notification_provider_message FOR INSERT
  WITH CHECK (tenant_id = current_setting('app.tenant', true));
-- A new send may take over an expired row of any tenant (record() updates expired rows only).
CREATE POLICY provider_message_replace ON notification_provider_message FOR UPDATE
  USING (expires_at <= now())
  WITH CHECK (tenant_id = current_setting('app.tenant', true));
-- The purge, from any session.
CREATE POLICY provider_message_purge ON notification_provider_message FOR DELETE USING (expires_at <= now());
```

A live row of another tenant is never touched: `record` inserts with `ON CONFLICT DO NOTHING` and then updates only a row whose `expires_at` has passed; under these policies a live row is simply not updated, without an error.
If your policy cannot allow a tenant-less read, declare your own `ProviderMessageTenantStore` or `DeliveryEventTenantResolver` bean, for example one that reads through a security-definer function.

## Event routing (since 1.5.0)

With `notification.routing.enabled=true` (module `notification-routing`, DD-41) this module adds two beans through `JdbcRoutingAutoConfiguration`.

### Dispatch store

`JdbcDispatchStore` (DD-43) is registered when `notification.store.type=jdbc`, on the store's DataSource, in place of the in-memory store.

- One row per `(event_id, channel, recipient_key)`: decisions are inserted with `INSERT ... ON CONFLICT DO NOTHING`, so a redelivered event changes nothing and no upsert is evaluated against another tenant's row.
- The dispatcher claims due rows with `FOR UPDATE SKIP LOCKED` and a lease (`lease_owner`, `lease_until`); a row whose lease ran out is claimable again, and an outcome is written only by the lease's owner.
- Recipient and template model are JSON text; `last_error` is redacted and cut to 2000 characters.
- Finished rows (every status but `PENDING`) are purged `notification.routing.dispatch.retention` (default 30 days) after their last change, by `JdbcStorePurger` with the other stores.
- Rows carry the event's `tenant_id`; under row-level security run the router and the dispatcher with a role or setting that admits the rows of every tenant they route.

### Outbox event source

`JdbcOutboxEventSource` (DD-42) is registered when `notification.routing.source.jdbc-outbox.enabled=true`, whatever the store type.
It reads a table the application owns and writes its transactional events to; it only ever runs `SELECT` on that table.

```yaml
notification:
  routing:
    enabled: true
    source:
      jdbc-outbox:
        enabled: true
        table: app.outbox              # optionally schema-qualified
        columns:                       # the defaults
          id: id                       # bigint from a sequence
          type: event_type
          key: event_key               # "" when the table has none
          tenant: tenant_id            # "" when the table has none
          payload: payload             # a JSON object (jsonb, json or text)
          created-at: created_at
        consumer: notifications        # cursor and processed set are kept per consumer
        poll-interval: PT1S
        batch-size: 100
        lease: PT30S
        retry-backoff: PT5S            # doubled per attempt
        max-retry-backoff: PT5M
        max-attempts: 0                # 0 retries for ever
        start-from: latest             # or earliest
        watermark-delay: PT10S
        # horizon-column: written_by   an xid8 column, DEFAULT pg_current_xact_id(); see below
        # event-id-prefix: "app.outbox:"   (the default: table name and a colon)
        # datasource-bean-name: outboxDataSource
```

Its own state is in `notification_outbox_cursor` (one row per consumer: low watermark, lease owner and expiry) and `notification_outbox_processed` (rows handled or waiting out a backoff above the watermark).
Grant the application role `SELECT` on the outbox table and `SELECT, INSERT, UPDATE, DELETE` on these two tables.
It needs PostgreSQL 13 or later (`pg_current_xact_id`, `pg_current_snapshot`).

> **Ids must be taken by the INSERT that writes them**, through `DEFAULT nextval(...)` or an identity on a sequence with `CACHE 1`.
> Ids taken earlier (Hibernate `allocationSize` greater than 1, a sequence `CACHE` greater than 1, a separate `SELECT nextval`) can commit after the watermark passed them, and those rows are skipped for good.
> If you cannot guarantee that, add a column `written_by xid8 NOT NULL DEFAULT pg_current_xact_id()` (indexed) and set `horizon-column: written_by`: the watermark then follows the writing transaction instead of the id (DD-42).
> The source logs a WARN at start when the id's sequence caches more than one value and no horizon column is set.
How it handles ids that commit out of order is in DD-42.

With Micrometer, the module registers per consumer `notification.routing.outbox.lag` (seconds since the oldest unprocessed routed row was written), `notification.routing.outbox.pending` (counted up to 10,000), and the counters `notification.routing.outbox.processed`, `.retried` and `.given-up`.

## Push devices (since 1.2.3)

`JdbcPushDeviceRegistry` keeps users' push devices in `<prefix>push_device` (DD-37), when `notification.push.devices.enabled=true`.

- One row per `(tenant_key, user_id, installation_id)` and per `(tenant_key, token_sha256)`; `token_sha256` is the full SHA-256 of the token, so the token itself is never indexed.
- `register` runs in one transaction under two advisory locks (`pg_advisory_xact_lock`, first on the scope and user, then on the scope and token): it removes the token from any other user or installation, upserts the device, and evicts the user's least recently seen devices beyond `max-devices-per-user`.
  Advisory locks need no grant.
  A deadlock or serialization failure (two registrations swapping tokens between two devices) or a unique key collision re-runs the whole transaction, up to three attempts.
- `last_seen_at` is database time, one `clock_timestamp()` reading taken after both locks are held; `activeDevices` leaves out devices not seen within `stale-after`.
- `devices(userId)` (since 1.3.1) lists every device of the user in the current scope, stale ones included, most recently seen first; like `activeDevices` it leaves out expired rows that wait for the purger.
- `expires_at` is `last_seen_at + purge-after` (default 270 days), so `JdbcStorePurger` deletes long-gone devices with the other stores; `purgeStale(olderThan)` deletes by last-seen time in the current scope.
- Every removal is logged at INFO with the count and the reason, never the token or its hash.

To add the table to a 1.3 schema, run its `CREATE TABLE` and `CREATE INDEX` statements from the reference DDL; nothing else changes.

## Template store

Since 1.3.0, `notification.template.store.type=jdbc` registers `JdbcTemplateStore` and `JdbcTemplateChangeFeed` (DD-38), independently of `notification.store.type`.
They use the same `schema`, `table-prefix` and `datasource-bean-name` as the other stores, and the tables `<prefix>template_version` and `<prefix>template_event` of the reference DDL.

```yaml
notification:
  template:
    legacy-helpers: false        # required with any template store
    store:
      type: jdbc
      poll-interval: 15s
      max-content-size: 256KB
```

| Property | Default | Meaning |
|---|---|---|
| `notification.store.jdbc.template.summary-function` | none | `SECURITY DEFINER` function the cross-tenant listing calls instead of reading the table. |
| `notification.store.jdbc.template.change-function` | none | `SECURITY DEFINER` function the change feed calls instead of reading the table. |

- Each write runs in one transaction that takes a transaction-scoped advisory lock on the key (`pg_advisory_xact_lock`), so concurrent writes to one key from any replica run one after the other, and appends its event row in the same transaction.
- Partial unique indexes keep at most one `DRAFT` and one `PUBLISHED` row per key.
- Keys carry their tenant (`NULL` for the default layer); the store does not read `TenantContext`.
- The change feed reads the event table every poll interval and holds no connection in between. It re-reads the events of the last minute (or four poll intervals) so an event whose transaction commits after a higher id is still delivered.

Grants for the application role:

```sql
GRANT SELECT, INSERT, UPDATE, DELETE
  ON notification_template_version, notification_template_event
  TO notification_app;
```

### Template store under row-level security

A pooled multi-tenant host typically lets every tenant read the default layer and lets only a platform session write it.
The host sets the session tenant itself: the target tenant for a tenant override, the platform session for the default layer.
`JdbcTemplateStoreRlsIT` runs the store as a non-owner role under exactly these policies, with the tenant in `app.tenant_id` and `'~pool'` as the platform session:

```sql
ALTER TABLE notification_template_version ENABLE ROW LEVEL SECURITY;
ALTER TABLE notification_template_version FORCE ROW LEVEL SECURITY;
CREATE POLICY template_select ON notification_template_version FOR SELECT TO notification_app
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '~pool') OR tenant_id IS NULL);
CREATE POLICY template_write ON notification_template_version FOR ALL TO notification_app
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '~pool')
         OR (tenant_id IS NULL AND current_setting('app.tenant_id', true) = '~pool'))
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '~pool')
         OR (tenant_id IS NULL AND current_setting('app.tenant_id', true) = '~pool'));
-- the same two policies on notification_template_event
```

Such a session cannot list other tenants' overrides or see their events.
Create these two functions, owned by a role that is not subject to the policies, and name them in the properties above; they return keys and metadata only, never content:

```sql
CREATE FUNCTION notification_template_summaries(p_channel varchar, p_template_id varchar)
RETURNS TABLE (tenant_id varchar, channel varchar, template_id varchar, locale varchar,
               version integer, status varchar, content_type varchar, revision bigint,
               created_by varchar, created_at timestamptz, updated_by varchar,
               updated_at timestamptz, published_by varchar, published_at timestamptz, note text,
               provider_status varchar, provider_ref varchar, provider_reason text)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT v.tenant_id, v.channel, v.template_id, v.locale, v.version, v.status, v.content_type,
         v.revision, v.created_by, v.created_at, v.updated_by, v.updated_at, v.published_by,
         v.published_at, v.note, v.provider_status, v.provider_ref, v.provider_reason
  FROM notification_template_version v
  WHERE v.status IN ('DRAFT', 'PUBLISHED')
    AND (p_channel IS NULL OR v.channel = p_channel)
    AND (p_template_id IS NULL OR v.template_id = p_template_id)
$$;

CREATE FUNCTION notification_template_changes(p_after bigint, p_limit integer)
RETURNS TABLE (id bigint, tenant_id varchar, channel varchar, template_id varchar, locale varchar)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT e.id, e.tenant_id, e.channel, e.template_id, e.locale FROM notification_template_event e
  WHERE e.id > p_after ORDER BY e.id LIMIT p_limit
$$;
```

```yaml
notification:
  store:
    jdbc:
      template:
        summary-function: notification_template_summaries
        change-function: notification_template_changes
```

## Dead-letter replay across replicas

`JdbcDeadLetterStore` implements `DeadLetterStore.claim` and `release` so several replicas can drain the same tenant without replaying an entry twice:

1. `claim(tenantId, limit, lease)` leases up to `limit` unclaimed entries, oldest first, in one `UPDATE ... RETURNING` statement over a `FOR UPDATE SKIP LOCKED` selection; `claim(tenantId, requestId, lease)` leases that one entry the same way, for single-entry replay.
2. After a successful replay, `remove(tenantId, requestId)` deletes the entry; removal is the acknowledgement.
3. After a failed replay, `release(tenantId, requestId)` clears the lease so the entry is claimable again at once.
4. An entry that is neither removed nor released, for example because the replica crashed, becomes claimable when its lease ends.

All expiry and lease arithmetic uses database time (`now()`), so replicas with skewed clocks still agree.
The REST replay endpoints follow this cycle, with the lease from `notification.dead-letter.replay-lease` (default `PT5M`).

## Expiry and purge

Each row has an `expires_at`, from `notification.idempotency.ttl` for idempotency rows, from `notification.audit.retention-days` (default 90) for audit rows, from `notification.push.devices.purge-after` (default 270 days after the device was last seen) for push devices, from `notification.webhooks.tenant-resolution.ttl` (default one day) for provider messages, and from the two retention properties for the other tables.
Expired rows are invisible to every read immediately; purging only reclaims the space.

- `purgeExpired(batchSize)` on each store deletes at most one batch of expired rows and returns the count.
- `JdbcStorePurger.purgeAll()` drains every registered store batch by batch.
- `IdempotencyStore.evictExpired()` on the JDBC store does the same for idempotency rows.
- With `notification.store.jdbc.purge.enabled=true`, a single daemon thread owned by the module calls `purgeAll()` every `purge.interval`; `@EnableScheduling` is not needed.

Purges on several replicas split the work through `SKIP LOCKED` instead of blocking each other.
Under row-level security a purge only reaches the rows its session can see, so run it with a tenant setting, or a role, that covers the rows to purge.

## Reads and bounds

- `DeadLetterStore.snapshot()` returns at most `notification.dead-letter.max-entries` rows, most recent first; it never loads the whole table.
- `DeadLetterStore.size()` is a global `COUNT`, not narrowed by `TenantContext`, matching the in-memory and Redis stores (row-level security still applies).
- `DeliveryEventStore.snapshot()` and `findByProviderMessageId()` return at most `notification.delivery-events.max-entries` rows, most recent first.
- `DeliveryEventStore.size()` is a `COUNT` across tenants (row-level security still applies).
- The `dlq` and `deliveryEvents` health indicators call `size()`, so every health check runs a `COUNT(*)` over the table.
  On a large table, switch them off with `management.health.dlq.enabled=false` and `management.health.delivery-events.enabled=false` (since 1.1.2), and watch DLQ growth through the DD-22 metrics instead.

## GraalVM native image

The stores use no reflection apart from Jackson on the model types they serialise.
`JdbcStoreRuntimeHints`, imported by the auto-configuration, registers binding hints for `NotificationRequest` (with its attachments and recipient subtypes), `NotificationResponse` and (since 1.2.3) `PushDevice`.
The provider message store (since 1.4.0) serialises nothing and needs no hints.
The dispatch store (since 1.5.0) serialises recipients, already covered, and plain maps; the outbox source reads payloads as plain maps.

## Testing

`./mvnw -pl notification-store-jdbc -am verify` runs the unit tests and, when Docker is available, the `*IT` integration tests against `postgres:16-alpine` through Testcontainers.
Without Docker the integration tests are skipped.
`JdbcPushDeviceRegistryIT` runs the registry contract shared with the in-memory registry (`PushDeviceRegistryContractTest`, from the notification-core test-jar), plus concurrent registrations and the batch purge.
