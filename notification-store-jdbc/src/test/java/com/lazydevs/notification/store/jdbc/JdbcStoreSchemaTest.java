package com.lazydevs.notification.store.jdbc;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcStoreSchemaTest {

    @Test
    void shippedResourceIsTheDefaultRendering() throws IOException {
        String resource;
        try (InputStream in = getClass().getResourceAsStream("/db/postgresql/notification-store.sql")) {
            assertThat(in).as("db/postgresql/notification-store.sql on the classpath").isNotNull();
            resource = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        assertThat(resource).isEqualTo(JdbcStoreSchema.postgresql(JdbcStoreTables.defaults()).ddl());
    }

    @Test
    void readmeReproducesTheReferenceDdl() throws IOException {
        // Tests run with the module directory as the working directory.
        String readme = Files.readString(Path.of("README.md"));

        assertThat(readme).contains(JdbcStoreSchema.postgresql(JdbcStoreTables.defaults()).ddl());
    }

    @Test
    void customPrefixAndSchemaQualifyTablesButNotIndexNames() {
        JdbcStoreSchema schema = JdbcStoreSchema.postgresql("ns_", "notify");

        assertThat(schema.statements()).hasSize(32);
        assertThat(schema.ddl())
                .contains("CREATE TABLE IF NOT EXISTS notify.ns_idempotency (")
                .contains("CREATE TABLE IF NOT EXISTS notify.ns_dead_letter (")
                .contains("CREATE TABLE IF NOT EXISTS notify.ns_delivery_event (")
                .contains("CREATE TABLE IF NOT EXISTS notify.ns_audit (")
                .contains("CREATE INDEX IF NOT EXISTS ns_audit_idem_key_idx ON notify.ns_audit")
                .contains("CONSTRAINT ns_audit_request_uq UNIQUE (tenant_key, request_id)")
                .contains("CREATE INDEX IF NOT EXISTS ns_dead_letter_expires_at_idx ON notify.ns_dead_letter (expires_at)")
                .contains("CONSTRAINT ns_idempotency_pk PRIMARY KEY")
                .contains("CREATE TABLE IF NOT EXISTS notify.ns_push_device (")
                .contains("CONSTRAINT ns_push_device_token_uq UNIQUE (tenant_key, token_sha256)")
                .contains("CREATE INDEX IF NOT EXISTS ns_push_device_token_hash_idx ON notify.ns_push_device")
                .contains("CREATE TABLE IF NOT EXISTS notify.ns_template_version (")
                .contains("CREATE TABLE IF NOT EXISTS notify.ns_template_event (")
                .contains("CREATE UNIQUE INDEX IF NOT EXISTS ns_template_version_published_uq"
                        + " ON notify.ns_template_version (tenant_key, channel, template_id, locale)"
                        + " WHERE status = 'PUBLISHED'")
                .contains("CREATE INDEX IF NOT EXISTS ns_template_event_key_idx ON notify.ns_template_event")
                .contains("CREATE TABLE IF NOT EXISTS notify.ns_provider_message (")
                .contains("CONSTRAINT ns_provider_message_pk PRIMARY KEY (provider_name, provider_message_id)")
                .contains("CREATE INDEX IF NOT EXISTS ns_provider_message_expires_at_idx"
                        + " ON notify.ns_provider_message (expires_at)")
                .contains("CREATE TABLE IF NOT EXISTS notify.ns_dispatch (")
                .contains("CONSTRAINT ns_dispatch_key_uq UNIQUE (event_id, channel, recipient_key)")
                .contains("CREATE INDEX IF NOT EXISTS ns_dispatch_due_idx ON notify.ns_dispatch (next_attempt_at)"
                        + " WHERE status = 'PENDING'")
                .contains("CREATE TABLE IF NOT EXISTS notify.ns_outbox_cursor (")
                .contains("CREATE TABLE IF NOT EXISTS notify.ns_outbox_processed (")
                .contains("CONSTRAINT ns_outbox_processed_pk PRIMARY KEY (consumer, outbox_id)")
                .doesNotContainPattern(
                        "notification_(idempotency|dead_letter|delivery_event|audit|push_device|template"
                                + "|provider_message|dispatch|outbox)")
                .doesNotContain("notify.ns_dead_letter_expires_at_idx");
    }

    @Test
    void emptyPrefixAndBlankSchemaAreAllowed() {
        JdbcStoreTables tables = new JdbcStoreTables("  ", "");

        assertThat(tables.schema()).isNull();
        assertThat(tables.deadLetter()).isEqualTo("dead_letter");
    }

    @Test
    void unsafeIdentifiersAreRejected() {
        assertThatThrownBy(() -> new JdbcStoreTables("public; DROP TABLE x", "notification_"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("schema");
        assertThatThrownBy(() -> new JdbcStoreTables(null, "bad-prefix"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("table-prefix");
        assertThatThrownBy(() -> new JdbcStoreTables(null, "1abc_"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("table-prefix");
    }
}
