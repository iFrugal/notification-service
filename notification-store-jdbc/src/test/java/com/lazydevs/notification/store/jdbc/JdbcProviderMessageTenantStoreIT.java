package com.lazydevs.notification.store.jdbc;

import com.lazydevs.notification.api.delivery.ProviderMessageTenant;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link JdbcProviderMessageTenantStore} (DD-39) against PostgreSQL: record,
 * lookup, no move to another tenant while live, replacement once expired,
 * purge; and the row-level security recipe of the module README, where the
 * lookup runs without a tenant.
 */
@Testcontainers(disabledWithoutDocker = true)
class JdbcProviderMessageTenantStoreIT {

    private static final JdbcStoreTables TABLES = new JdbcStoreTables("notify", "ns_");
    private static final Duration TTL = Duration.ofHours(24);

    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;
    private static JdbcClient jdbc;

    private JdbcProviderMessageTenantStore store;

    @BeforeAll
    static void startDatabase() {
        postgres = PostgresTestSupport.startPostgres();
        dataSource = PostgresTestSupport.dataSource(postgres);
        jdbc = JdbcClient.create(dataSource);
        jdbc.sql("CREATE SCHEMA notify").update();
        PostgresTestSupport.createTables(jdbc, TABLES);
        PostgresTestSupport.createTables(jdbc, JdbcStoreTables.defaults());
    }

    @AfterAll
    static void stopDatabase() {
        dataSource.close();
        postgres.stop();
    }

    @BeforeEach
    void setUp() {
        PostgresTestSupport.truncate(jdbc, TABLES);
        PostgresTestSupport.truncate(jdbc, JdbcStoreTables.defaults());
        store = new JdbcProviderMessageTenantStore(jdbc, TABLES, TTL);
    }

    private static ProviderMessageTenant mapping(String provider, String messageId, String tenant) {
        return new ProviderMessageTenant(provider, messageId, tenant, Instant.now().truncatedTo(ChronoUnit.MICROS));
    }

    @Test
    void recordThenFind_byProviderAndMessageId() {
        ProviderMessageTenant acme = mapping("ses", "m-1", "acme");
        store.record(acme);
        store.record(mapping("twilio", "m-1", "globex"));

        assertThat(store.find("ses", "m-1")).contains(acme);
        assertThat(store.find("twilio", "m-1")).get().extracting(ProviderMessageTenant::tenantId)
                .isEqualTo("globex");
        assertThat(store.find("ses", "unknown")).isEmpty();
        assertThat(store.find(null, "m-1")).isEmpty();
        assertThat(store.find("ses", null)).isEmpty();
    }

    @Test
    void aLiveMappingIsNeverMovedToAnotherTenant() {
        store.record(mapping("ses", "m-1", "acme"));
        store.record(mapping("ses", "m-1", "globex"));

        assertThat(store.find("ses", "m-1")).get().extracting(ProviderMessageTenant::tenantId).isEqualTo("acme");
    }

    @Test
    void anExpiredMappingIsHidden_replacedByTheNextRecord_andPurged() {
        store.record(mapping("ses", "m-1", "acme"));
        store.record(mapping("ses", "m-2", "acme"));
        PostgresTestSupport.expire(jdbc, TABLES.providerMessage(), "true");

        assertThat(store.find("ses", "m-1")).isEmpty();

        store.record(mapping("ses", "m-1", "globex"));
        assertThat(store.find("ses", "m-1")).get().extracting(ProviderMessageTenant::tenantId)
                .isEqualTo("globex");

        assertThat(store.purgeExpired(10)).isEqualTo(1);
        assertThat(store.purgeExpired(10)).isZero();
        assertThat(store.find("ses", "m-1")).isPresent();
    }

    @Test
    void expiresAtIsTheTtlAfterTheRecord() {
        store.record(mapping("ses", "m-1", "acme"));

        Boolean withinTtl = jdbc.sql("SELECT expires_at BETWEEN now() + INTERVAL '23 hours 59 minutes'"
                        + " AND now() + INTERVAL '24 hours 1 minute' FROM " + TABLES.providerMessage())
                .query(Boolean.class).single();
        assertThat(withinTtl).isTrue();
    }

    @Test
    void purgerDrainsTheProviderMessageTable() {
        store.record(mapping("ses", "m-1", "acme"));
        PostgresTestSupport.expire(jdbc, TABLES.providerMessage(), "true");

        assertThat(new JdbcStorePurger(java.util.List.of(store), 10).purgeAll()).isEqualTo(1);
    }

    /**
     * The README recipe: writes are tenant-checked, the lookup (which runs
     * without a tenant) may read every row, and an expired row of another
     * tenant may be replaced.
     */
    @Nested
    class UnderRowLevelSecurity {

        private static final String ROLE = "pm_app";
        private static final String PASSWORD = "pm-secret";

        private HikariDataSource acmeDataSource;
        private HikariDataSource globexDataSource;
        private HikariDataSource noTenantDataSource;

        @BeforeEach
        void policies() {
            String table = JdbcStoreTables.defaults().providerMessage();
            Long roles = jdbc.sql("SELECT COUNT(*) FROM pg_roles WHERE rolname = '" + ROLE + "'")
                    .query(Long.class).single();
            if (roles == 0L) {
                jdbc.sql("CREATE ROLE " + ROLE + " LOGIN PASSWORD '" + PASSWORD + "' NOSUPERUSER NOBYPASSRLS")
                        .update();
                jdbc.sql("GRANT SELECT, INSERT, UPDATE, DELETE ON " + table + " TO " + ROLE).update();
                jdbc.sql("ALTER TABLE " + table + " ENABLE ROW LEVEL SECURITY").update();
                jdbc.sql("ALTER TABLE " + table + " FORCE ROW LEVEL SECURITY").update();
                jdbc.sql("CREATE POLICY provider_message_lookup ON " + table + " FOR SELECT USING (true)")
                        .update();
                jdbc.sql("CREATE POLICY provider_message_insert ON " + table + " FOR INSERT"
                        + " WITH CHECK (tenant_id = current_setting('app.tenant', true))").update();
                jdbc.sql("CREATE POLICY provider_message_replace ON " + table + " FOR UPDATE"
                        + " USING (expires_at <= now())"
                        + " WITH CHECK (tenant_id = current_setting('app.tenant', true))").update();
                jdbc.sql("CREATE POLICY provider_message_purge ON " + table + " FOR DELETE"
                        + " USING (expires_at <= now())").update();
            }
            acmeDataSource = PostgresTestSupport.dataSource(postgres, ROLE, PASSWORD, "SET app.tenant = 'acme'");
            globexDataSource = PostgresTestSupport.dataSource(postgres, ROLE, PASSWORD, "SET app.tenant = 'globex'");
            noTenantDataSource = PostgresTestSupport.dataSource(postgres, ROLE, PASSWORD, null);
        }

        @org.junit.jupiter.api.AfterEach
        void close() {
            acmeDataSource.close();
            globexDataSource.close();
            noTenantDataSource.close();
        }

        private JdbcProviderMessageTenantStore storeOf(HikariDataSource source) {
            return new JdbcProviderMessageTenantStore(JdbcClient.create(source), JdbcStoreTables.defaults(), TTL);
        }

        @Test
        void tenantWritesIt_theTenantLessLookupFindsIt() {
            storeOf(acmeDataSource).record(mapping("ses", "m-1", "acme"));

            assertThat(storeOf(noTenantDataSource).find("ses", "m-1")).get()
                    .extracting(ProviderMessageTenant::tenantId).isEqualTo("acme");
        }

        @Test
        void aWriteForAnotherTenantIsRefused_aLiveRowIsNotTaken() {
            JdbcProviderMessageTenantStore acme = storeOf(acmeDataSource);
            JdbcProviderMessageTenantStore globex = storeOf(globexDataSource);

            assertThatThrownBy(() -> acme.record(mapping("ses", "m-1", "globex")))
                    .isInstanceOf(DataAccessException.class);
            acme.record(mapping("ses", "m-1", "acme"));
            // A live row of another tenant is kept, and that is not an error.
            assertThatCode(() -> globex.record(mapping("ses", "m-1", "globex"))).doesNotThrowAnyException();

            assertThat(globex.find("ses", "m-1")).get().extracting(ProviderMessageTenant::tenantId)
                    .isEqualTo("acme");
        }

        @Test
        void anExpiredRowOfAnotherTenantIsReplaced_andPurgedByAnyRole() {
            storeOf(acmeDataSource).record(mapping("ses", "m-1", "acme"));
            storeOf(acmeDataSource).record(mapping("ses", "m-2", "acme"));
            PostgresTestSupport.expire(jdbc, JdbcStoreTables.defaults().providerMessage(), "true");

            storeOf(globexDataSource).record(mapping("ses", "m-1", "globex"));

            assertThat(storeOf(noTenantDataSource).find("ses", "m-1")).get()
                    .extracting(ProviderMessageTenant::tenantId).isEqualTo("globex");
            assertThat(storeOf(noTenantDataSource).purgeExpired(10)).isEqualTo(1);
        }
    }
}
