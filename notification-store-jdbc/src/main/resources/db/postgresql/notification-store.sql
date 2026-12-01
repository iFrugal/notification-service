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
