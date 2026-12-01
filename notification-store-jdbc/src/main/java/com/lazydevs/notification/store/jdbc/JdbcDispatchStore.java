package com.lazydevs.notification.store.jdbc;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.model.FailureType;
import com.lazydevs.notification.api.model.Recipient;
import com.lazydevs.notification.api.routing.DispatchFailure;
import com.lazydevs.notification.api.routing.DispatchFilter;
import com.lazydevs.notification.api.routing.DispatchRecord;
import com.lazydevs.notification.api.routing.DispatchStatus;
import com.lazydevs.notification.api.routing.DispatchStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * PostgreSQL-backed {@link DispatchStore} (DD-43) on the {@code dispatch}
 * table of {@link JdbcStoreSchema}.
 *
 * <ul>
 *   <li>{@link #recordAll} inserts each decision with
 *       {@code INSERT ... ON CONFLICT DO NOTHING} in one transaction: an existing
 *       record is never touched, so there is no upsert that row-level security
 *       could evaluate against another tenant's row.</li>
 *   <li>{@link #claimDue} leases due rows with {@code FOR UPDATE SKIP LOCKED},
 *       so replicas claiming at the same time never get the same row; a row whose
 *       lease has run out is claimable again.</li>
 *   <li>Outcomes are written only while the caller still holds the row
 *       ({@code lease_owner}), so a dispatcher that lost its lease cannot overwrite
 *       the outcome of the one that took over.</li>
 *   <li>Times are database time, except {@code next_attempt_at} of a retry, which
 *       the dispatcher computes.</li>
 *   <li>Recipient and model are JSON text written with the store's own mapper; a
 *       recipient that no longer reads comes back {@code null} and the dispatcher
 *       marks the dispatch dead.</li>
 *   <li>Finished rows (every status but {@code PENDING}) are purged
 *       {@code retention} after their last change, with the other stores.</li>
 * </ul>
 *
 * <p>Rows carry the event's {@code tenant_id}. Under row-level security the
 * router and the dispatcher must run with a role or setting that admits the
 * rows they write and claim, as for the other stores' purge.
 *
 * @since 1.5.0
 */
@Slf4j
public class JdbcDispatchStore implements DispatchStore, JdbcPurgeableStore {

    private static final TypeReference<Map<String, Object>> MODEL_TYPE = new TypeReference<>() {
    };
    private static final String COLUMNS = "id, tenant_id, event_id, event_type, channel, recipient_key, recipient,"
            + " template_id, model, locale, status, skip_reason, attempts, next_attempt_at, last_failure_type,"
            + " last_error, provider_message_id, occurred_at, expires_at, created_at, updated_at";
    private static final String HELD = " WHERE id = :id AND status = 'PENDING' AND lease_owner = :owner";
    private static final String RELEASE = ", lease_owner = NULL, lease_until = NULL, updated_at = now()";

    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final long retentionMillis;
    private final String table;

    private final String insertSql;
    private final String claimSql;
    private final String renewSql;
    private final String sentSql;
    private final String retrySql;
    private final String deadSql;
    private final String expiredSql;
    private final String skippedSql;
    private final String findSql;
    private final String requeueSql;
    private final String purgeSql;
    private final String purgeExpiredSql;

    /**
     * @param dataSource the database
     * @param json       the mapper for the recipient and model columns
     * @param tables     table names
     * @param retention  how long a finished row is kept after its last change, positive
     */
    public JdbcDispatchStore(DataSource dataSource, ObjectMapper json, JdbcStoreTables tables, Duration retention) {
        Objects.requireNonNull(dataSource, "dataSource");
        this.jdbc = JdbcClient.create(dataSource);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.json = Objects.requireNonNull(json, "json");
        this.retentionMillis = JdbcStoreSupport.millis(
                JdbcStoreSupport.requirePositive(retention, "notification.routing.dispatch.retention"));
        String t = tables.dispatch();
        this.table = t;
        this.insertSql = "INSERT INTO " + t + " (id, tenant_id, event_id, event_type, channel, recipient_key,"
                + " recipient, template_id, model, locale, status, skip_reason, attempts, next_attempt_at,"
                + " occurred_at, expires_at, created_at, updated_at) VALUES (:id, :tenant, :eventId, :eventType,"
                + " :channel, :recipientKey, :recipient, :templateId, :model, :locale, :status, :skipReason, 0,"
                + " CASE WHEN :status = 'PENDING' THEN COALESCE(CAST(:next AS TIMESTAMPTZ), now())"
                + " ELSE CAST(:next AS TIMESTAMPTZ) END, :occurredAt, :expiresAt, now(), now())"
                + " ON CONFLICT DO NOTHING";
        this.claimSql = "UPDATE " + t + " SET lease_owner = :owner, lease_until = "
                + JdbcStoreSupport.nowPlusMillis("lease") + ", attempts = attempts + 1, updated_at = now()"
                + " WHERE id IN (SELECT id FROM " + t + " WHERE status = 'PENDING' AND next_attempt_at <= now()"
                + " AND (lease_until IS NULL OR lease_until <= now())"
                + " ORDER BY next_attempt_at, id LIMIT :limit FOR UPDATE SKIP LOCKED)"
                + " RETURNING " + COLUMNS;
        this.renewSql = "UPDATE " + t + " SET lease_until = " + JdbcStoreSupport.nowPlusMillis("lease")
                + ", updated_at = now()" + HELD;
        this.sentSql = "UPDATE " + t + " SET status = 'SENT', provider_message_id = :messageId,"
                + " next_attempt_at = NULL" + RELEASE + HELD;
        this.retrySql = "UPDATE " + t + " SET next_attempt_at = :next, last_failure_type = :failureType,"
                + " last_error = :error" + RELEASE + HELD;
        this.deadSql = "UPDATE " + t + " SET status = 'DEAD', next_attempt_at = NULL,"
                + " last_failure_type = :failureType, last_error = :error" + RELEASE + HELD;
        this.expiredSql = "UPDATE " + t + " SET status = 'EXPIRED', next_attempt_at = NULL" + RELEASE + HELD;
        this.skippedSql = "UPDATE " + t + " SET status = 'SKIPPED', skip_reason = :reason, next_attempt_at = NULL"
                + RELEASE + HELD;
        this.findSql = "SELECT " + COLUMNS + " FROM " + t + " WHERE id = :id";
        this.requeueSql = "UPDATE " + t + " SET status = 'PENDING', attempts = 0, next_attempt_at = now(),"
                + " expires_at = NULL" + RELEASE + " WHERE id = :id AND status IN ('DEAD', 'EXPIRED')";
        this.purgeSql = "DELETE FROM " + t + " WHERE status <> 'PENDING' AND updated_at < :olderThan";
        this.purgeExpiredSql = "DELETE FROM " + t + " WHERE id IN (SELECT id FROM " + t
                + " WHERE status <> 'PENDING' AND updated_at < now() - (:retention * INTERVAL '1 millisecond')"
                + " LIMIT :limit FOR UPDATE SKIP LOCKED)";
    }

    @Override
    public List<DispatchRecord> recordAll(List<DispatchRecord> records) {
        Objects.requireNonNull(records, "records");
        if (records.isEmpty()) {
            return List.of();
        }
        List<DispatchRecord> inserted = transactions.execute(status -> {
            List<DispatchRecord> written = new ArrayList<>();
            for (DispatchRecord r : records) {
                int rows = jdbc.sql(insertSql)
                        .param("id", r.id(), Types.VARCHAR)
                        .param("tenant", r.tenantId(), Types.VARCHAR)
                        .param("eventId", r.eventId(), Types.VARCHAR)
                        .param("eventType", r.eventType(), Types.VARCHAR)
                        .param("channel", r.channel().name(), Types.VARCHAR)
                        .param("recipientKey", r.recipientKey(), Types.VARCHAR)
                        .param("recipient", writeRecipient(r.recipient()), Types.VARCHAR)
                        .param("templateId", r.templateId(), Types.VARCHAR)
                        .param("model", writeModel(r.model()), Types.VARCHAR)
                        .param("locale", r.locale(), Types.VARCHAR)
                        .param("status", r.status().name(), Types.VARCHAR)
                        .param("skipReason", r.skipReason(), Types.VARCHAR)
                        .param("next", JdbcStoreSupport.timestamp(r.nextAttemptAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                        .param("occurredAt", JdbcStoreSupport.timestamp(r.occurredAt()))
                        .param("expiresAt", JdbcStoreSupport.timestamp(r.expiresAt()),
                                Types.TIMESTAMP_WITH_TIMEZONE)
                        .update();
                if (rows == 1) {
                    written.add(r);
                }
            }
            return written;
        });
        return inserted == null ? List.of() : inserted;
    }

    @Override
    public List<DispatchRecord> claimDue(int limit, Duration lease, String owner) {
        Objects.requireNonNull(owner, "owner");
        List<DispatchRecord> claimed = new ArrayList<>(jdbc.sql(claimSql)
                .param("owner", owner, Types.VARCHAR)
                .param("lease", JdbcStoreSupport.millis(JdbcStoreSupport.requirePositive(lease, "lease")))
                .param("limit", JdbcStoreSupport.requirePositive(limit, "limit"))
                .query(this::map)
                .list());
        claimed.sort(Comparator.comparing(DispatchRecord::nextAttemptAt,
                Comparator.nullsFirst(Comparator.naturalOrder())).thenComparing(DispatchRecord::id));
        return claimed;
    }

    @Override
    public boolean renewLease(String id, String owner, Duration lease) {
        return jdbc.sql(renewSql).param("id", id).param("owner", owner)
                .param("lease", JdbcStoreSupport.millis(JdbcStoreSupport.requirePositive(lease, "lease")))
                .update() == 1;
    }

    @Override
    public boolean markSent(String id, String owner, String providerMessageId) {
        return jdbc.sql(sentSql).param("id", id).param("owner", owner)
                .param("messageId", providerMessageId, Types.VARCHAR).update() == 1;
    }

    @Override
    public boolean markRetry(String id, String owner, Instant nextAttemptAt, DispatchFailure failure) {
        Objects.requireNonNull(nextAttemptAt, "nextAttemptAt");
        return jdbc.sql(retrySql).param("id", id).param("owner", owner)
                .param("next", JdbcStoreSupport.timestamp(nextAttemptAt))
                .param("failureType", failure.failureType().name())
                .param("error", failure.describe(), Types.VARCHAR)
                .update() == 1;
    }

    @Override
    public boolean markDead(String id, String owner, DispatchFailure failure) {
        return jdbc.sql(deadSql).param("id", id).param("owner", owner)
                .param("failureType", failure.failureType().name())
                .param("error", failure.describe(), Types.VARCHAR)
                .update() == 1;
    }

    @Override
    public boolean markExpired(String id, String owner) {
        return jdbc.sql(expiredSql).param("id", id).param("owner", owner).update() == 1;
    }

    @Override
    public boolean markSkipped(String id, String owner, String reason) {
        return jdbc.sql(skippedSql).param("id", id).param("owner", owner)
                .param("reason", reason, Types.VARCHAR).update() == 1;
    }

    @Override
    public Optional<DispatchRecord> find(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return jdbc.sql(findSql).param("id", id).query(this::map).optional();
    }

    @Override
    public List<DispatchRecord> list(DispatchFilter filter) {
        Objects.requireNonNull(filter, "filter");
        StringBuilder sql = new StringBuilder("SELECT ").append(COLUMNS).append(" FROM ").append(table)
                .append(" WHERE 1 = 1");
        Map<String, Object> params = new LinkedHashMap<>();
        if (filter.status() != null) {
            sql.append(" AND status = :status");
            params.put("status", filter.status().name());
        }
        if (filter.tenantId() != null) {
            sql.append(" AND tenant_key = :tenant");
            params.put("tenant", filter.tenantId());
        }
        if (filter.eventType() != null) {
            sql.append(" AND event_type = :eventType");
            params.put("eventType", filter.eventType());
        }
        if (filter.eventId() != null) {
            sql.append(" AND event_id = :eventId");
            params.put("eventId", filter.eventId());
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset");
        params.put("limit", filter.limit());
        params.put("offset", filter.offset());
        return jdbc.sql(sql.toString()).params(params).query(this::map).list();
    }

    @Override
    public boolean requeue(String id) {
        return id != null && jdbc.sql(requeueSql).param("id", id).update() == 1;
    }

    @Override
    public int purge(Instant olderThan) {
        Objects.requireNonNull(olderThan, "olderThan");
        return jdbc.sql(purgeSql).param("olderThan", JdbcStoreSupport.timestamp(olderThan)).update();
    }

    /** Finished rows older than the retention, in batches, for {@link JdbcStorePurger}. */
    @Override
    public int purgeExpired(int batchSize) {
        return jdbc.sql(purgeExpiredSql)
                .param("retention", retentionMillis)
                .param("limit", JdbcStoreSupport.requirePositive(batchSize, "batchSize"))
                .update();
    }

    private String writeRecipient(Recipient recipient) {
        if (recipient == null) {
            return null;
        }
        try {
            return json.writerFor(Recipient.class).writeValueAsString(recipient);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Dispatch recipient cannot be written as JSON", e);
        }
    }

    private String writeModel(Map<String, Object> model) {
        try {
            return json.writeValueAsString(model == null ? Map.of() : model);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Dispatch model cannot be written as JSON: " + e.getOriginalMessage(),
                    e);
        }
    }

    private DispatchRecord map(ResultSet rs, int rowNum) throws SQLException {
        String id = rs.getString("id");
        return DispatchRecord.builder()
                .id(id)
                .tenantId(rs.getString("tenant_id"))
                .eventId(rs.getString("event_id"))
                .eventType(rs.getString("event_type"))
                .channel(Channel.valueOf(rs.getString("channel")))
                .recipientKey(rs.getString("recipient_key"))
                .recipient(readRecipient(id, rs.getString("recipient")))
                .templateId(rs.getString("template_id"))
                .model(readModel(id, rs.getString("model")))
                .locale(rs.getString("locale"))
                .status(JdbcStoreSupport.enumOrDefault(DispatchStatus.class, rs.getString("status"),
                        DispatchStatus.UNKNOWN))
                .skipReason(rs.getString("skip_reason"))
                .attempts(rs.getInt("attempts"))
                .nextAttemptAt(JdbcStoreSupport.instant(rs, "next_attempt_at"))
                .lastFailureType(rs.getString("last_failure_type") == null ? null
                        : JdbcStoreSupport.enumOrDefault(FailureType.class, rs.getString("last_failure_type"),
                        FailureType.UNKNOWN))
                .lastError(rs.getString("last_error"))
                .providerMessageId(rs.getString("provider_message_id"))
                .occurredAt(JdbcStoreSupport.instant(rs, "occurred_at"))
                .expiresAt(JdbcStoreSupport.instant(rs, "expires_at"))
                .createdAt(JdbcStoreSupport.instant(rs, "created_at"))
                .updatedAt(JdbcStoreSupport.instant(rs, "updated_at"))
                .build();
    }

    private Recipient readRecipient(String id, String text) {
        if (text == null) {
            return null;
        }
        try {
            return json.readValue(text, Recipient.class);
        } catch (JsonProcessingException e) {
            log.warn("Dispatch {} has a recipient that does not read: {}", id, e.getOriginalMessage());
            return null;
        }
    }

    private Map<String, Object> readModel(String id, String text) {
        if (text == null) {
            return Map.of();
        }
        try {
            Map<String, Object> model = json.readValue(text, MODEL_TYPE);
            return model == null ? Map.of() : model;
        } catch (JsonProcessingException e) {
            log.warn("Dispatch {} has a model that does not read: {}", id, e.getOriginalMessage());
            return Map.of();
        }
    }
}
