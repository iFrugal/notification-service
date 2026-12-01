package com.lazydevs.notification.store.jdbc;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lazydevs.notification.api.routing.EventHandler;
import com.lazydevs.notification.api.routing.EventSource;
import com.lazydevs.notification.api.routing.NotificationEvent;
import com.lazydevs.notification.api.util.PiiMasking;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * {@link EventSource} over a host-owned transactional outbox table (DD-42).
 *
 * <p>The table is only read ({@code SELECT}), so the source works with a
 * read-only role on it. The source's own state lives in two tables of
 * {@link JdbcStoreSchema}: a cursor row per consumer (low watermark and lease)
 * and a processed set ({@code processed_at}, attempts, backoff, last error).
 *
 * <p>Per poll:
 * <ol>
 *   <li>In one short transaction: take a transaction-level advisory lock on the
 *       consumer (released at commit, so it works behind a transaction-pooling
 *       PgBouncer), note the newest id, the snapshot's xmin and the transaction's
 *       own id, take or renew the lease (another live owner means this replica
 *       is idle), and read up to {@code batch-size} rows above the watermark that
 *       are neither processed nor waiting out a backoff, oldest first. Rows of
 *       event types the handler does not route are not read.</li>
 *   <li>Hand each event to the handler outside any transaction. Success marks it
 *       processed; a failure records the attempt and a doubled backoff, and the
 *       poll goes on with the next event. Each mark renews the lease and stops
 *       the batch when the lease was lost.</li>
 *   <li>Advance the watermark to just below the lowest unprocessed row, but never
 *       past the newest id that can no longer commit late ({@link XidHorizon}),
 *       and delete the processed marks at or below it.</li>
 * </ol>
 * A lower id that commits after higher ones is read on the first poll after
 * its commit; nothing is skipped and nothing waits on a time window. No
 * connection is held between polls (no {@code LISTEN}), so idle-connection
 * kills do not matter. Requires PostgreSQL 13 or later.
 *
 * @since 1.5.0
 */
@Slf4j
public class JdbcOutboxEventSource implements EventSource {

    private static final TypeReference<Map<String, Object>> PAYLOAD_TYPE = new TypeReference<>() {
    };
    /** The lag figures look at this many rows above the watermark at most. */
    static final int LAG_SCAN_CAP = 10_000;
    /** Where the event type filter goes in a statement template. */
    private static final String TYPES = "{types}";
    private static final int MAX_ERROR_LENGTH = 2000;
    /** Backoff doubles at most this many times; beyond it {@code power(2, n)} would overflow a double. */
    static final int MAX_BACKOFF_EXPONENT = 30;

    private final JdbcOutboxSettings settings;
    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final LongSupplier monotonicMillis;
    private final XidHorizon horizon;

    private final String lockKey;
    private final String ensureCursorSql;
    private final String snapshotSql;
    private final String cursorSql;
    private final String takeLeaseSql;
    private final String renewLeaseSql;
    private final String releaseSql;
    private final String rowsSql;
    private final String lagSql;
    private final String markProcessedSql;
    private final String markFailedSql;
    private final String giveUpSql;
    private final String advanceCursorSql;
    private final String lowestUnprocessedSql;
    private final String setWatermarkSql;
    private final String pruneSql;
    private final String typeFilter;
    private final String sequenceCacheSql;
    /** Whether the watermark is an xid over the horizon column rather than an outbox id. */
    private final boolean xidHorizon;

    private final AtomicLong processed = new AtomicLong();
    private final AtomicLong retried = new AtomicLong();
    private final AtomicLong givenUp = new AtomicLong();
    private volatile long pending;
    private volatile long oldestPendingAgeMillis;
    private volatile long watermark = -1;
    private volatile boolean active;

    private ScheduledExecutorService executor;
    private volatile EventHandler handler;
    private volatile boolean running;

    public JdbcOutboxEventSource(DataSource dataSource, ObjectMapper json, JdbcStoreTables tables,
                                 JdbcOutboxSettings settings) {
        this(dataSource, json, tables, settings, () -> System.nanoTime() / 1_000_000L);
    }

    /** @param monotonicMillis a monotonic clock in milliseconds; a test seam */
    JdbcOutboxEventSource(DataSource dataSource, ObjectMapper json, JdbcStoreTables tables,
                          JdbcOutboxSettings settings, LongSupplier monotonicMillis) {
        Objects.requireNonNull(dataSource, "dataSource");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.jdbc = JdbcClient.create(dataSource);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.json = Objects.requireNonNull(json, "json");
        this.monotonicMillis = Objects.requireNonNull(monotonicMillis, "monotonicMillis");
        this.horizon = new XidHorizon(settings.watermarkDelay().toMillis());

        String outbox = settings.table();
        String id = "o." + settings.idColumn();
        String cursor = tables.outboxCursor();
        String marks = tables.outboxProcessed();
        String lease = JdbcStoreSupport.nowPlusMillis("lease");
        this.lockKey = cursor + ":" + settings.consumer();
        this.xidHorizon = settings.horizonColumn() != null;
        String horizon = xidHorizon ? "o." + settings.horizonColumn() : null;
        // Rows not yet settled: above the id watermark, or (with a horizon column) at or above the xid watermark.
        String above = xidHorizon ? horizon + " >= CAST(CAST(:watermark AS TEXT) AS xid8)" : id + " > :watermark";
        String latest = xidHorizon ? "CAST(CAST(pg_snapshot_xmin(pg_current_snapshot()) AS TEXT) AS BIGINT)"
                : "(SELECT COALESCE(max(" + settings.idColumn() + "), 0) FROM " + outbox + ")";

        this.ensureCursorSql = "INSERT INTO " + cursor + " (consumer, low_watermark, updated_at) VALUES (:consumer,"
                + " CASE WHEN :latest THEN " + latest + " ELSE 0 END, now()) ON CONFLICT (consumer) DO NOTHING";
        // The sequence behind the id: owned by the column (serial, identity) or named in its default.
        this.sequenceCacheSql = "SELECT max(s.seqcache) FROM pg_sequence s"
                + " WHERE s.seqrelid = to_regclass(pg_get_serial_sequence(:table, :column))"
                + " OR s.seqrelid IN (SELECT dep.refobjid FROM pg_attrdef d"
                + " JOIN pg_attribute a ON a.attrelid = d.adrelid AND a.attnum = d.adnum"
                + " JOIN pg_depend dep ON dep.classid = 'pg_attrdef'::regclass AND dep.objid = d.oid"
                + " AND dep.refclassid = 'pg_class'::regclass"
                + " WHERE d.adrelid = to_regclass(:table) AND a.attname = lower(:column))";
        // Before anything takes a row lock (which would give the transaction an id of its own): the newest
        // committed id and the snapshot's xmin, then the transaction's own id, assigned after that snapshot.
        this.snapshotSql = "SELECT COALESCE((SELECT max(" + settings.idColumn() + ") FROM " + outbox + "), 0)"
                + " AS max_id, pg_snapshot_xmin(pg_current_snapshot())::text AS xmin,"
                + " pg_current_xact_id()::text AS xid";
        this.cursorSql = "SELECT low_watermark, lease_owner, COALESCE(lease_until > now(), false) AS leased FROM "
                + cursor + " WHERE consumer = :consumer FOR UPDATE";
        this.takeLeaseSql = "UPDATE " + cursor + " SET lease_owner = :owner, lease_until = " + lease
                + ", updated_at = now() WHERE consumer = :consumer";
        this.renewLeaseSql = "UPDATE " + cursor + " SET lease_until = " + lease + ", updated_at = now()"
                + " WHERE consumer = :consumer AND lease_owner = :owner";
        this.releaseSql = "UPDATE " + cursor + " SET lease_owner = NULL, lease_until = NULL, updated_at = now()"
                + " WHERE consumer = :consumer AND lease_owner = :owner";
        this.typeFilter = " AND o." + settings.typeColumn() + " IN (:types)";
        String notDone = " AND NOT EXISTS (SELECT 1 FROM " + marks + " p WHERE p.consumer = :consumer"
                + " AND p.outbox_id = " + id + " AND (p.processed_at IS NOT NULL OR p.next_attempt_at > now()))";
        String notProcessed = " AND NOT EXISTS (SELECT 1 FROM " + marks + " p WHERE p.consumer = :consumer"
                + " AND p.outbox_id = " + id + " AND p.processed_at IS NOT NULL)";
        this.rowsSql = "SELECT " + id + " AS id, o." + settings.typeColumn() + " AS type, "
                + optionalColumn(settings.keyColumn()) + " AS entity_key, "
                + optionalColumn(settings.tenantColumn()) + " AS tenant, CAST(o." + settings.payloadColumn()
                + " AS TEXT) AS payload, o." + settings.createdAtColumn() + " AS created_at FROM " + outbox + " o"
                + " WHERE " + above + TYPES + notDone + " ORDER BY " + id + " LIMIT :limit";
        this.lagSql = "SELECT count(*) FILTER (WHERE NOT s.done) AS pending,"
                + " (EXTRACT(EPOCH FROM now() - min(s.created_at) FILTER (WHERE NOT s.done)) * 1000)::bigint"
                + " AS oldest_ms FROM (SELECT o." + settings.createdAtColumn() + " AS created_at,"
                + " EXISTS (SELECT 1 FROM " + marks + " p WHERE p.consumer = :consumer AND p.outbox_id = " + id
                + " AND p.processed_at IS NOT NULL) AS done FROM " + outbox + " o WHERE " + above
                + TYPES + " ORDER BY " + id + " LIMIT " + LAG_SCAN_CAP + ") s";
        this.markProcessedSql = "INSERT INTO " + marks + " (consumer, outbox_id, processed_at, attempts)"
                + " VALUES (:consumer, :outboxId, now(), 1) ON CONFLICT (consumer, outbox_id) DO UPDATE"
                + " SET processed_at = now(), next_attempt_at = NULL, attempts = " + marks + ".attempts + 1";
        this.markFailedSql = "INSERT INTO " + marks + " (consumer, outbox_id, attempts, next_attempt_at, last_error)"
                + " VALUES (:consumer, :outboxId, 1, now() + (:base * INTERVAL '1 millisecond'), :error)"
                + " ON CONFLICT (consumer, outbox_id) DO UPDATE SET attempts = " + marks + ".attempts + 1,"
                + " next_attempt_at = now() + (LEAST(:base * power(2, LEAST(" + marks + ".attempts, "
                + MAX_BACKOFF_EXPONENT + ")), :max)"
                + " * INTERVAL '1 millisecond'), last_error = EXCLUDED.last_error RETURNING attempts";
        this.giveUpSql = "UPDATE " + marks + " SET processed_at = now(), next_attempt_at = NULL"
                + " WHERE consumer = :consumer AND outbox_id = :outboxId";
        this.advanceCursorSql = "SELECT low_watermark FROM " + cursor
                + " WHERE consumer = :consumer AND lease_owner = :owner FOR UPDATE";
        String order = xidHorizon ? horizon : id;
        this.lowestUnprocessedSql = "SELECT CAST(" + order + " AS TEXT) AS id FROM " + outbox + " o WHERE " + above
                + TYPES + notProcessed + " ORDER BY " + order + " LIMIT 1";
        this.setWatermarkSql = "UPDATE " + cursor + " SET low_watermark = :watermark, updated_at = now()"
                + " WHERE consumer = :consumer";
        this.pruneSql = xidHorizon
                ? "DELETE FROM " + marks + " p WHERE p.consumer = :consumer AND NOT EXISTS (SELECT 1 FROM " + outbox
                        + " o WHERE " + id + " = p.outbox_id AND " + above + ")"
                : "DELETE FROM " + marks + " WHERE consumer = :consumer AND outbox_id <= :watermark";
    }

    private static String optionalColumn(String column) {
        return column == null ? "CAST(NULL AS TEXT)" : "CAST(o." + column + " AS TEXT)";
    }

    @Override
    public String name() {
        return "jdbc-outbox:" + settings.consumer();
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public synchronized void start(EventHandler handler) {
        if (executor != null) {
            return;
        }
        this.handler = Objects.requireNonNull(handler, "handler");
        ensureCursor();
        running = true;
        executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "notification-outbox-" + settings.consumer());
            thread.setDaemon(true);
            return thread;
        });
        long millis = settings.pollInterval().toMillis();
        executor.scheduleWithFixedDelay(this::pollLoop, 0, millis, TimeUnit.MILLISECONDS);
        log.info("Outbox event source started: consumer={}, owner={}, table={}, pollInterval={}",
                settings.consumer(), settings.owner(), settings.table(), settings.pollInterval());
    }

    @Override
    public synchronized void stop() {
        running = false;
        if (executor != null) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException _) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
            executor = null;
        }
        // Hand the consumer over at once instead of after the lease runs out.
        try {
            jdbc.sql(releaseSql).param("consumer", settings.consumer()).param("owner", settings.owner()).update();
        } catch (RuntimeException e) {
            log.warn("Could not release the outbox lease of {}; it runs out by itself: {}", settings.consumer(),
                    e.toString());
        }
        active = false;
    }

    /** Create this consumer's cursor row if it has none ({@code start-from} decides where it starts). */
    void ensureCursor() {
        jdbc.sql(ensureCursorSql)
                .param("consumer", settings.consumer())
                .param("latest", settings.startFrom() == JdbcOutboxSettings.StartFrom.LATEST)
                .update();
        if (!xidHorizon) {
            warnIfIdsMayCommitOutOfOrder();
        }
    }

    /**
     * Without a horizon column the watermark assumes each id is taken by the {@code INSERT} that writes
     * it. A sequence that hands out cached blocks breaks that: an id can be taken long before it is
     * written, and a row written after the watermark passed its id is never read (DD-42).
     */
    private void warnIfIdsMayCommitOutOfOrder() {
        try {
            Long cache = jdbc.sql(sequenceCacheSql)
                    .param("table", settings.table())
                    .param("column", settings.idColumn())
                    .query(Long.class).list().stream().filter(Objects::nonNull).findFirst().orElse(null);
            if (cache != null && cache > 1) {
                log.warn("The sequence behind {}.{} caches {} values per session: ids can be taken long before"
                                + " the row is written, and the outbox source may then skip rows for good. Add an"
                                + " xid8 column with DEFAULT pg_current_xact_id() and set"
                                + " notification.routing.source.jdbc-outbox.horizon-column (DD-42).",
                        settings.table(), settings.idColumn(), cache);
            }
        } catch (RuntimeException e) {
            log.debug("Could not read the sequence of {}.{}: {}", settings.table(), settings.idColumn(),
                    e.toString());
        }
    }

    private void pollLoop() {
        // An exception escaping a scheduled task cancels every later run.
        try {
            int read;
            do {
                read = pollOnce(handler);
            } while (running && read >= settings.batchSize());
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable e) { // NOSONAR - an escaping Error would cancel every later poll
            log.warn("Outbox poll of {} failed; retrying next poll: {}", settings.consumer(),
                    PiiMasking.redact(e.toString()));
        }
    }

    // ------------------------------------------------------------------ one poll

    /**
     * One poll: claim, handle, advance.
     *
     * @return the number of events read; 0 also when another replica holds the lease
     */
    int pollOnce(EventHandler eventHandler) {
        Optional<Set<String>> types = eventHandler.eventTypes();
        Claim claim = transactions.execute(status -> claim(types));
        if (claim == null) {
            active = false;
            return 0;
        }
        active = true;
        long horizonSafe = horizon.observe(claim.maxId(), claim.xmin(), claim.xid(), monotonicMillis.getAsLong());
        for (OutboxRow row : claim.rows()) {
            if (!handleOne(eventHandler, row)) {
                log.warn("Outbox lease of {} was lost during a batch; another replica continues",
                        settings.consumer());
                return claim.rows().size();
            }
        }
        long safe = xidHorizon ? claim.xmin() : horizonSafe;
        transactions.executeWithoutResult(status -> advance(types, safe));
        return claim.rows().size();
    }

    private Claim claim(Optional<Set<String>> types) {
        Boolean locked = jdbc.sql("SELECT pg_try_advisory_xact_lock(hashtextextended(:key, 0))")
                .param("key", lockKey).query(Boolean.class).single();
        if (!Boolean.TRUE.equals(locked)) {
            return null;
        }
        Map<String, Object> snapshot = jdbc.sql(snapshotSql).query().singleRow();
        Optional<CursorRow> cursorRow = jdbc.sql(cursorSql).param("consumer", settings.consumer())
                .query((rs, n) -> new CursorRow(rs.getLong("low_watermark"), rs.getString("lease_owner"),
                        rs.getBoolean("leased")))
                .optional();
        if (cursorRow.isEmpty()) {
            throw new IllegalStateException("The outbox cursor of consumer '" + settings.consumer()
                    + "' is missing; it is created when the source starts");
        }
        CursorRow cursor = cursorRow.get();
        if (cursor.leased() && !settings.owner().equals(cursor.owner())) {
            return null;
        }
        jdbc.sql(takeLeaseSql).param("owner", settings.owner()).param("consumer", settings.consumer())
                .param("lease", settings.lease().toMillis()).update();
        watermark = cursor.watermark();
        List<OutboxRow> rows = types.isPresent() && types.get().isEmpty() ? List.of()
                : typed(rowsSql, types)
                .param("watermark", cursor.watermark())
                .param("consumer", settings.consumer())
                .param("limit", settings.batchSize())
                .query(JdbcOutboxEventSource::row)
                .list();
        recordLag(types, cursor.watermark());
        return new Claim(number(snapshot.get("max_id")), Long.parseLong(snapshot.get("xmin").toString()),
                Long.parseLong(snapshot.get("xid").toString()), rows);
    }

    private void recordLag(Optional<Set<String>> types, long fromWatermark) {
        if (types.isPresent() && types.get().isEmpty()) {
            pending = 0;
            oldestPendingAgeMillis = 0;
            return;
        }
        Map<String, Object> lag = typed(lagSql, types)
                .param("consumer", settings.consumer())
                .param("watermark", fromWatermark)
                .query().singleRow();
        pending = number(lag.get("pending"));
        oldestPendingAgeMillis = Math.max(0, number(lag.get("oldest_ms")));
    }

    /** {@code template} with the event type filter when the handler names its types, without it otherwise. */
    private JdbcClient.StatementSpec typed(String template, Optional<Set<String>> types) {
        if (types.isEmpty()) {
            return jdbc.sql(template.replace(TYPES, ""));
        }
        return jdbc.sql(template.replace(TYPES, typeFilter)).param("types", List.copyOf(types.get()));
    }

    /** @return {@code false} when the lease was lost and the batch must stop */
    private boolean handleOne(EventHandler eventHandler, OutboxRow row) {
        NotificationEvent event;
        try {
            event = toEvent(row);
        } catch (RuntimeException e) {
            // A row that cannot become an event never will: logged once, then marked processed.
            log.error("Outbox row {} of {} is not a readable event and is skipped: {}", row.id(), settings.table(),
                    PiiMasking.redact(e.getMessage()));
            givenUp.incrementAndGet();
            return markSafely(row.id(), null);
        }
        try (MDC.MDCCloseable _ = MDC.putCloseable("eventId", event.id());
             MDC.MDCCloseable _ = MDC.putCloseable("tenantId", event.tenantId())) {
            try {
                eventHandler.handle(event);
            } catch (VirtualMachineError e) {
                throw e;
            } catch (Throwable e) { // NOSONAR - an Error of one event (NoClassDefFoundError) fails that event only
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                return markSafely(row.id(), e);
            }
            return markSafely(row.id(), null);
        }
    }

    /**
     * {@link #mark}, but a failure to write the mark does not stop the batch: the row is simply read
     * again on a later poll, which the idempotent handler tolerates.
     */
    private boolean markSafely(long outboxId, Throwable failure) {
        try {
            return mark(outboxId, failure);
        } catch (RuntimeException e) {
            log.warn("Could not record the outcome of outbox event {} of {}; it is read again later: {}", outboxId,
                    settings.table(), PiiMasking.redact(e.toString()));
            return true;
        }
    }

    /** Mark one row processed ({@code failure == null}) or failed, renewing the lease in the same transaction. */
    private boolean mark(long outboxId, Throwable failure) {
        Boolean held = transactions.execute(status -> {
            int renewed = jdbc.sql(renewLeaseSql).param("consumer", settings.consumer())
                    .param("owner", settings.owner()).param("lease", settings.lease().toMillis()).update();
            if (renewed == 0) {
                return false;
            }
            if (failure == null) {
                jdbc.sql(markProcessedSql).param("consumer", settings.consumer()).param("outboxId", outboxId)
                        .update();
                return true;
            }
            int attempts = jdbc.sql(markFailedSql)
                    .param("consumer", settings.consumer())
                    .param("outboxId", outboxId)
                    .param("base", settings.retryBackoff().toMillis())
                    .param("max", settings.maxRetryBackoff().toMillis())
                    .param("error", error(failure), Types.VARCHAR)
                    .query(Integer.class).single();
            if (settings.maxAttempts() > 0 && attempts >= settings.maxAttempts()) {
                jdbc.sql(giveUpSql).param("consumer", settings.consumer()).param("outboxId", outboxId).update();
                givenUp.incrementAndGet();
                log.error("Outbox event {} of {} given up after {} attempts: {}", outboxId, settings.table(),
                        attempts, error(failure));
            } else {
                retried.incrementAndGet();
                log.warn("Outbox event {} of {} failed (attempt {}); retrying after a backoff: {}", outboxId,
                        settings.table(), attempts, error(failure));
            }
            return true;
        });
        if (Boolean.TRUE.equals(held) && failure == null) {
            processed.incrementAndGet();
        }
        return Boolean.TRUE.equals(held);
    }

    private void advance(Optional<Set<String>> types, long horizonSafe) {
        Optional<Long> current = jdbc.sql(advanceCursorSql).param("consumer", settings.consumer())
                .param("owner", settings.owner()).query(Long.class).optional();
        if (current.isEmpty()) {
            return;
        }
        long previous = current.get();
        Long lowest = types.isPresent() && types.get().isEmpty() ? null
                : typed(lowestUnprocessedSql, types)
                .param("watermark", previous)
                .param("consumer", settings.consumer())
                .query(String.class).optional().map(Long::parseLong).orElse(null);
        long next;
        if (xidHorizon) {
            // Inclusive: rows at or above the watermark xid are still read. Every row of a transaction
            // below the snapshot's xmin is visible now or never will be, whatever its id.
            next = Math.max(previous, lowest == null ? horizonSafe : Math.min(horizonSafe, lowest));
        } else {
            next = XidHorizon.nextWatermark(previous, horizonSafe, lowest);
        }
        if (next != previous) {
            jdbc.sql(setWatermarkSql).param("watermark", next).param("consumer", settings.consumer()).update();
        }
        jdbc.sql(pruneSql).param("consumer", settings.consumer()).param("watermark", next).update();
        watermark = next;
    }

    private NotificationEvent toEvent(OutboxRow row) {
        Map<String, Object> payload;
        try {
            payload = row.payload() == null ? Map.of() : json.readValue(row.payload(), PAYLOAD_TYPE);
        } catch (Exception e) {
            throw new IllegalArgumentException("payload is not a JSON object", e);
        }
        return new NotificationEvent(settings.eventIdPrefix() + row.id(), row.type(),
                blankToNull(row.tenant()), blankToNull(row.key()),
                row.createdAt() == null ? Instant.now() : row.createdAt(),
                payload == null ? Map.of() : new LinkedHashMap<>(payload));
    }

    private static String error(Throwable failure) {
        String text = PiiMasking.redact(failure.toString());
        return text.length() <= MAX_ERROR_LENGTH ? text : text.substring(0, MAX_ERROR_LENGTH);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static long number(Object value) {
        return value == null ? 0L : ((Number) value).longValue();
    }

    private static OutboxRow row(ResultSet rs, int rowNum) throws SQLException {
        Object created = rs.getObject("created_at");
        Instant createdAt = switch (created) {
            case null -> null;
            case OffsetDateTime odt -> odt.toInstant();
            case Timestamp ts -> ts.toInstant();
            default -> rs.getObject("created_at", OffsetDateTime.class).toInstant();
        };
        return new OutboxRow(rs.getLong("id"), rs.getString("type"), rs.getString("entity_key"),
                rs.getString("tenant"), rs.getString("payload"), createdAt);
    }

    // ------------------------------------------------------------------ observability

    /**
     * Figures for metrics: the lag figures come from the last poll and look at
     * no more than {@value #LAG_SCAN_CAP} rows above the watermark.
     *
     * @param active           whether this replica held the lease at its last poll
     * @param watermark        the low watermark at the last poll, -1 before the first
     * @param pending          unprocessed routed rows above the watermark (capped)
     * @param oldestPendingAge age in milliseconds of the oldest of them, 0 for none
     * @param processed        events handled since start
     * @param retried          failed attempts since start
     * @param givenUp          events given up (unreadable, or out of attempts) since start
     */
    public record Stats(boolean active, long watermark, long pending, long oldestPendingAge, long processed,
                        long retried, long givenUp) {
    }

    public Stats stats() {
        return new Stats(active, watermark, pending, oldestPendingAgeMillis, processed.get(), retried.get(),
                givenUp.get());
    }

    /** The consumer name. */
    public String consumer() {
        return settings.consumer();
    }

    private record CursorRow(long watermark, String owner, boolean leased) {
    }

    private record OutboxRow(long id, String type, String key, String tenant, String payload, Instant createdAt) {
    }

    private record Claim(long maxId, long xmin, long xid, List<OutboxRow> rows) {
    }
}
