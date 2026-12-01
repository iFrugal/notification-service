package com.lazydevs.notification.store.jdbc;

import com.lazydevs.notification.api.delivery.ProviderMessageTenant;
import com.lazydevs.notification.api.delivery.ProviderMessageTenantStore;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * PostgreSQL-backed {@link ProviderMessageTenantStore} (DD-39), table
 * {@code <prefix>provider_message}, one row per
 * {@code (provider_name, provider_message_id)}.
 *
 * <p>{@code expires_at} is the database's {@code now()} at the time of the
 * record plus {@code notification.webhooks.tenant-resolution.ttl}, database
 * time as in the other JDBC stores; {@code created_at} is the mapping's own
 * {@code createdAt}. A live row is never
 * moved to another tenant; an expired one is replaced by the next record and
 * otherwise purged with the other stores.
 *
 * <p>The lookup runs without a tenant bound, because a delivery callback does
 * not carry one. A database that enforces row-level security on this table
 * must let the library's role read it without a tenant, by a policy of the
 * application's own (see the module README).
 *
 * @since 1.4.0
 */
public class JdbcProviderMessageTenantStore implements ProviderMessageTenantStore, JdbcPurgeableStore {

    private final JdbcClient jdbc;
    private final long ttlMillis;

    private final String insertSql;
    private final String replaceExpiredSql;
    private final String findSql;
    private final String purgeSql;

    /**
     * @param jdbc   the client over the store's DataSource
     * @param tables the table names
     * @param ttl    how long a mapping is live after its {@code createdAt}, positive
     */
    public JdbcProviderMessageTenantStore(JdbcClient jdbc, JdbcStoreTables tables, Duration ttl) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.ttlMillis = JdbcStoreSupport.millis(
                JdbcStoreSupport.requirePositive(ttl, "notification.webhooks.tenant-resolution.ttl"));
        String t = tables.providerMessage();
        // Two statements, not INSERT ... ON CONFLICT DO UPDATE ... WHERE: under row-level security
        // PostgreSQL may check the UPDATE policies against the conflicting row before the WHERE
        // (16.16 does, 16.15 did not), so an upsert can fail on a live row of another tenant
        // instead of leaving it alone. A plain UPDATE skips rows its policies do not admit.
        this.insertSql = "INSERT INTO " + t + " (provider_name, provider_message_id, tenant_id, created_at,"
                + " expires_at) VALUES (:provider, :messageId, :tenant, :createdAt, "
                + JdbcStoreSupport.nowPlusMillis("ttl") + ")"
                + " ON CONFLICT (provider_name, provider_message_id) DO NOTHING";
        this.replaceExpiredSql = "UPDATE " + t + " SET tenant_id = :tenant, created_at = :createdAt, expires_at = "
                + JdbcStoreSupport.nowPlusMillis("ttl")
                + " WHERE provider_name = :provider AND provider_message_id = :messageId AND expires_at <= now()";
        this.findSql = "SELECT provider_name, provider_message_id, tenant_id, created_at FROM " + t
                + " WHERE provider_name = :provider AND provider_message_id = :messageId AND expires_at > now()";
        this.purgeSql = "DELETE FROM " + t + " WHERE (provider_name, provider_message_id) IN"
                + " (SELECT provider_name, provider_message_id FROM " + t
                + " WHERE expires_at <= now() LIMIT :limit FOR UPDATE SKIP LOCKED)";
    }

    /**
     * Insert the mapping; when a row for the message exists, replace it only if it has
     * expired. A live row, of any tenant, is left as it is and is not an error.
     *
     * @throws org.springframework.dao.DataAccessException when the database refuses the
     *         write, for example a row-level security policy that does not admit the
     *         mapping's tenant; the send path logs and swallows it
     */
    @Override
    public void record(ProviderMessageTenant mapping) {
        Objects.requireNonNull(mapping, "mapping");
        if (write(insertSql, mapping) == 0) {
            write(replaceExpiredSql, mapping);
        }
    }

    private int write(String sql, ProviderMessageTenant mapping) {
        return jdbc.sql(sql)
                .param("provider", mapping.providerName(), Types.VARCHAR)
                .param("messageId", mapping.providerMessageId(), Types.VARCHAR)
                .param("tenant", mapping.tenantId(), Types.VARCHAR)
                .param("createdAt", JdbcStoreSupport.timestamp(mapping.createdAt()))
                .param("ttl", ttlMillis)
                .update();
    }

    @Override
    public Optional<ProviderMessageTenant> find(String providerName, String providerMessageId) {
        if (providerName == null || providerMessageId == null) {
            return Optional.empty();
        }
        return jdbc.sql(findSql)
                .param("provider", providerName, Types.VARCHAR)
                .param("messageId", providerMessageId, Types.VARCHAR)
                .query(JdbcProviderMessageTenantStore::map)
                .optional();
    }

    @Override
    public int purgeExpired(int batchSize) {
        return jdbc.sql(purgeSql)
                .param("limit", JdbcStoreSupport.requirePositive(batchSize, "batchSize"))
                .update();
    }

    private static ProviderMessageTenant map(ResultSet rs, int rowNum) throws SQLException {
        return new ProviderMessageTenant(
                rs.getString("provider_name"),
                rs.getString("provider_message_id"),
                rs.getString("tenant_id"),
                JdbcStoreSupport.instant(rs, "created_at"));
    }
}
