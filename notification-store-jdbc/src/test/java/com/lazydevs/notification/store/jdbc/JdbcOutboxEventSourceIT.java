package com.lazydevs.notification.store.jdbc;

import com.lazydevs.notification.api.routing.EventHandler;
import com.lazydevs.notification.api.routing.NotificationEvent;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * {@link JdbcOutboxEventSource} (DD-42) against PostgreSQL: out-of-order
 * commits delivered exactly once, failure and backoff retry, competing
 * consumers, watermark advance and pruning, type filtering, unreadable rows,
 * giving up, and the scheduled loop.
 */
@Testcontainers(disabledWithoutDocker = true)
class JdbcOutboxEventSourceIT {

    private static final JdbcStoreTables TABLES = JdbcStoreTables.defaults();
    private static final String OUTBOX = "app.outbox";

    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;
    private static JdbcClient jdbc;

    private final ConcurrentLinkedQueue<NotificationEvent> handled = new ConcurrentLinkedQueue<>();
    private final EventHandler collect = handled::add;

    @BeforeAll
    static void startDatabase() {
        postgres = PostgresTestSupport.startPostgres();
        dataSource = PostgresTestSupport.dataSource(postgres);
        jdbc = JdbcClient.create(dataSource);
        PostgresTestSupport.createTables(jdbc, TABLES);
        jdbc.sql("CREATE SCHEMA app").update();
        jdbc.sql("""
                CREATE TABLE app.outbox (
                    id         BIGSERIAL PRIMARY KEY,
                    tenant_id  TEXT,
                    event_type TEXT        NOT NULL,
                    event_key  TEXT,
                    payload    JSONB       NOT NULL,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
                )""").update();
        // Ids handed out in blocks, as an ORM with allocationSize > 1 does; the xid8 column
        // records the transaction that wrote each row.
        jdbc.sql("CREATE SEQUENCE app.preallocated_seq CACHE 50").update();
        jdbc.sql("""
                CREATE TABLE app.preallocated_outbox (
                    id         BIGINT      PRIMARY KEY DEFAULT nextval('app.preallocated_seq'),
                    tenant_id  TEXT,
                    event_type TEXT        NOT NULL,
                    event_key  TEXT,
                    payload    JSONB       NOT NULL,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    written_by XID8        NOT NULL DEFAULT pg_current_xact_id()
                )""").update();
    }

    @AfterAll
    static void stopDatabase() {
        dataSource.close();
        postgres.stop();
    }

    @BeforeEach
    void setUp() {
        jdbc.sql("TRUNCATE app.outbox RESTART IDENTITY").update();
        jdbc.sql("TRUNCATE app.preallocated_outbox").update();
        jdbc.sql("TRUNCATE " + TABLES.outboxCursor() + ", " + TABLES.outboxProcessed()).update();
    }

    private static JdbcOutboxSettings settings(String owner, int batchSize, Duration retryBackoff, int maxAttempts) {
        return new JdbcOutboxSettings(OUTBOX, "id", "event_type", "event_key", "tenant_id", "payload",
                "created_at", "notifications", owner, Duration.ofMillis(50), batchSize, Duration.ofSeconds(30),
                retryBackoff, Duration.ofMinutes(5), maxAttempts, "outbox:",
                JdbcOutboxSettings.StartFrom.EARLIEST, Duration.ZERO, null);
    }

    private static JdbcOutboxEventSource source(String owner) {
        return source(settings(owner, 100, Duration.ofMinutes(1), 0));
    }

    private static JdbcOutboxEventSource source(JdbcOutboxSettings settings) {
        JdbcOutboxEventSource source = new JdbcOutboxEventSource(dataSource, PostgresTestSupport.JSON, TABLES,
                settings);
        source.ensureCursor();
        return source;
    }

    private static long insert(String type, String tenant, String payload) {
        return jdbc.sql("INSERT INTO app.outbox (tenant_id, event_type, event_key, payload) VALUES"
                        + " (:tenant, :type, 'order-42', CAST(:payload AS JSONB)) RETURNING id")
                .param("tenant", tenant).param("type", type).param("payload", payload)
                .query(Long.class).single();
    }

    private static long watermark() {
        return jdbc.sql("SELECT low_watermark FROM " + TABLES.outboxCursor() + " WHERE consumer = 'notifications'")
                .query(Long.class).single();
    }

    private static int marks() {
        return jdbc.sql("SELECT count(*) FROM " + TABLES.outboxProcessed()).query(Integer.class).single();
    }

    private List<String> handledIds() {
        return handled.stream().map(NotificationEvent::id).toList();
    }

    @Test
    void eventFields_comeFromTheRow() {
        insert("ORDER_SHIPPED", "shop-1", "{\"orderId\": \"order-42\", \"total\": 12.5}");
        JdbcOutboxEventSource source = source("a");

        assertThat(source.pollOnce(collect)).isEqualTo(1);

        NotificationEvent event = handled.peek();
        assertThat(event.id()).isEqualTo("outbox:1");
        assertThat(event.type()).isEqualTo("ORDER_SHIPPED");
        assertThat(event.tenantId()).isEqualTo("shop-1");
        assertThat(event.key()).isEqualTo("order-42");
        assertThat(event.payload()).containsEntry("orderId", "order-42").containsEntry("total", 12.5);
        assertThat(event.occurredAt()).isNotNull();
        assertThat(source.stats().processed()).isEqualTo(1);
        assertThat(source.stats().active()).isTrue();
    }

    @Test
    void outOfOrderCommits_areEachDeliveredExactlyOnce_andTheWatermarkWaitsForTheLateOne() throws Exception {
        JdbcOutboxEventSource source = source("a");
        try (Connection open = dataSource.getConnection()) {
            open.setAutoCommit(false);
            long first;
            try (PreparedStatement insert = open.prepareStatement("INSERT INTO app.outbox (event_type, payload)"
                    + " VALUES ('ORDER_SHIPPED', '{\"n\": 1}') RETURNING id"); ResultSet rs = insert.executeQuery()) {
                rs.next();
                first = rs.getLong(1);
            }
            long second = insert("ORDER_SHIPPED", null, "{\"n\": 2}");
            assertThat(first).isLessThan(second);

            // Id 2 committed while id 1 is still open: 2 is delivered, the watermark stays below 1.
            for (int i = 0; i < 4; i++) {
                source.pollOnce(collect);
            }
            assertThat(handledIds()).containsExactly("outbox:" + second);
            assertThat(watermark()).isZero();
            assertThat(source.stats().pending()).isZero();

            open.commit();
        }

        for (int i = 0; i < 4; i++) {
            source.pollOnce(collect);
        }
        assertThat(handledIds()).containsExactly("outbox:2", "outbox:1");
        assertThat(watermark()).isEqualTo(2);
        assertThat(marks()).isZero();
    }

    @Test
    void rolledBackId_doesNotHoldTheWatermark() throws Exception {
        JdbcOutboxEventSource source = source("a");
        try (Connection open = dataSource.getConnection()) {
            open.setAutoCommit(false);
            try (PreparedStatement insert = open.prepareStatement("INSERT INTO app.outbox (event_type, payload)"
                    + " VALUES ('ORDER_SHIPPED', '{}')")) {
                insert.executeUpdate();
            }
            insert("ORDER_SHIPPED", null, "{}");
            open.rollback();
        }

        for (int i = 0; i < 4; i++) {
            source.pollOnce(collect);
        }

        assertThat(handledIds()).containsExactly("outbox:2");
        assertThat(watermark()).isEqualTo(2);
    }

    @Test
    void handlerFailure_isRetriedAfterItsBackoff_whileOtherEventsGoOn() {
        insert("ORDER_SHIPPED", null, "{\"n\": 1}");
        insert("ORDER_SHIPPED", null, "{\"n\": 2}");
        AtomicInteger calls = new AtomicInteger();
        EventHandler flaky = event -> {
            if (event.id().equals("outbox:1") && calls.getAndIncrement() == 0) {
                throw new IllegalStateException("directory unavailable");
            }
            handled.add(event);
        };
        JdbcOutboxEventSource source = source("a");

        source.pollOnce(flaky);
        assertThat(handledIds()).containsExactly("outbox:2");
        assertThat(source.stats().retried()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT last_error FROM " + TABLES.outboxProcessed() + " WHERE outbox_id = 1")
                .query(String.class).single()).contains("directory unavailable");

        // Waiting out its backoff: not read again, and it holds the watermark.
        assertThat(source.pollOnce(flaky)).isZero();
        assertThat(watermark()).isZero();

        jdbc.sql("UPDATE " + TABLES.outboxProcessed() + " SET next_attempt_at = now() - INTERVAL '1 second'")
                .update();
        assertThat(source.pollOnce(flaky)).isEqualTo(1);
        assertThat(handledIds()).containsExactly("outbox:2", "outbox:1");
        source.pollOnce(flaky);
        source.pollOnce(flaky);
        assertThat(watermark()).isEqualTo(2);
    }

    @Test
    void backoff_doublesPerAttempt() {
        insert("ORDER_SHIPPED", null, "{}");
        JdbcOutboxEventSource source = source(settings("a", 100, Duration.ofSeconds(10), 0));
        EventHandler failing = event -> {
            throw new IllegalStateException("down");
        };

        source.pollOnce(failing);
        double first = delaySeconds();
        jdbc.sql("UPDATE " + TABLES.outboxProcessed() + " SET next_attempt_at = now()").update();
        source.pollOnce(failing);
        double second = delaySeconds();

        assertThat(first).isBetween(9.0, 10.5);
        assertThat(second).isBetween(19.0, 20.5);
    }

    private static double delaySeconds() {
        return jdbc.sql("SELECT EXTRACT(EPOCH FROM next_attempt_at - now()) FROM " + TABLES.outboxProcessed())
                .query(Double.class).single();
    }

    @Test
    void maxAttempts_givesUpOnAPoisonEvent() {
        insert("ORDER_SHIPPED", null, "{}");
        JdbcOutboxEventSource source = source(settings("a", 100, Duration.ofMillis(1), 2));
        EventHandler failing = event -> {
            throw new IllegalStateException("poison");
        };

        source.pollOnce(failing);
        jdbc.sql("UPDATE " + TABLES.outboxProcessed() + " SET next_attempt_at = now() - INTERVAL '1 second'")
                .update();
        source.pollOnce(failing);
        source.pollOnce(failing);
        source.pollOnce(failing);

        assertThat(source.stats().givenUp()).isEqualTo(1);
        assertThat(watermark()).isEqualTo(1);
    }

    @Test
    void competingConsumers_oneHoldsTheLease_theOtherTakesOverAfterRelease() {
        insert("ORDER_SHIPPED", null, "{}");
        JdbcOutboxEventSource a = source("a");
        JdbcOutboxEventSource b = source("b");

        assertThat(a.pollOnce(collect)).isEqualTo(1);
        insert("ORDER_SHIPPED", null, "{}");
        assertThat(b.pollOnce(collect)).isZero();
        assertThat(b.stats().active()).isFalse();

        a.stop();
        assertThat(b.pollOnce(collect)).isEqualTo(1);
        assertThat(handledIds()).containsExactly("outbox:1", "outbox:2");
    }

    @Test
    void competingConsumers_pollingTogether_neverDeliverAnEventTwice() throws Exception {
        for (int i = 0; i < 300; i++) {
            insert("ORDER_SHIPPED", null, "{}");
        }
        int replicas = 4;
        ExecutorService pool = Executors.newFixedThreadPool(replicas);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int r = 0; r < replicas; r++) {
            JdbcOutboxEventSource replica = source(settings("r" + r, 25, Duration.ofMinutes(1), 0));
            Callable<Void> poller = () -> {
                go.await();
                for (int i = 0; i < 40; i++) {
                    replica.pollOnce(collect);
                }
                return null;
            };
            futures.add(pool.submit(poller));
        }
        go.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();

        assertThat(handled).hasSize(300);
        assertThat(new HashSet<>(handledIds())).hasSize(300);
    }

    @Test
    void handlerTypes_filterTheRead_andTheWatermarkPassesOtherTypes() {
        insert("ORDER_SHIPPED", null, "{}");
        insert("INVENTORY_COUNTED", null, "{}");
        insert("PAYMENT_FAILED", null, "{}");
        EventHandler routed = new EventHandler() {
            @Override
            public void handle(NotificationEvent event) {
                handled.add(event);
            }

            @Override
            public Optional<Set<String>> eventTypes() {
                return Optional.of(Set.of("ORDER_SHIPPED", "PAYMENT_FAILED"));
            }
        };
        JdbcOutboxEventSource source = source("a");

        for (int i = 0; i < 4; i++) {
            source.pollOnce(routed);
        }

        assertThat(handled).extracting(NotificationEvent::type).containsExactly("ORDER_SHIPPED", "PAYMENT_FAILED");
        assertThat(watermark()).isEqualTo(3);
        assertThat(marks()).isZero();
    }

    @Test
    void noRoutedTypes_readsNothing_butStillAdvances() {
        insert("ORDER_SHIPPED", null, "{}");
        EventHandler none = new EventHandler() {
            @Override
            public void handle(NotificationEvent event) {
                handled.add(event);
            }

            @Override
            public Optional<Set<String>> eventTypes() {
                return Optional.of(Collections.emptySet());
            }
        };
        JdbcOutboxEventSource source = source("a");

        for (int i = 0; i < 4; i++) {
            source.pollOnce(none);
        }

        assertThat(handled).isEmpty();
        assertThat(watermark()).isEqualTo(1);
    }

    @Test
    void unreadablePayload_isSkippedOnce_andDoesNotBlock() {
        insert("ORDER_SHIPPED", null, "[1, 2]");
        insert("ORDER_SHIPPED", null, "{}");
        JdbcOutboxEventSource source = source("a");

        for (int i = 0; i < 4; i++) {
            source.pollOnce(collect);
        }

        assertThat(handledIds()).containsExactly("outbox:2");
        assertThat(source.stats().givenUp()).isEqualTo(1);
        assertThat(watermark()).isEqualTo(2);
    }

    @Test
    void startFromLatest_skipsRowsWrittenBeforeTheFirstStart() {
        insert("ORDER_SHIPPED", null, "{}");
        JdbcOutboxSettings base = settings("a", 100, Duration.ofMinutes(1), 0);
        JdbcOutboxEventSource source = source(new JdbcOutboxSettings(base.table(), base.idColumn(),
                base.typeColumn(), base.keyColumn(), base.tenantColumn(), base.payloadColumn(),
                base.createdAtColumn(), base.consumer(), base.owner(), base.pollInterval(), base.batchSize(),
                base.lease(), base.retryBackoff(), base.maxRetryBackoff(), base.maxAttempts(), base.eventIdPrefix(),
                JdbcOutboxSettings.StartFrom.LATEST, base.watermarkDelay(), null));
        insert("ORDER_SHIPPED", null, "{}");

        source.pollOnce(collect);

        assertThat(handledIds()).containsExactly("outbox:2");
    }

    @Test
    void scheduledLoop_deliversAndStops() {
        JdbcOutboxEventSource source = source("a");
        source.start(collect);
        try {
            insert("ORDER_SHIPPED", null, "{}");
            await().atMost(Duration.ofSeconds(10)).until(() -> handled.size() == 1);
        } finally {
            source.stop();
        }
        assertThat(jdbc.sql("SELECT lease_owner IS NULL FROM " + TABLES.outboxCursor()).query(Boolean.class).single())
                .isTrue();
    }

    // ------------------------------------------------------------------ review findings

    private static JdbcOutboxSettings horizonSettings(String table, String horizonColumn) {
        return new JdbcOutboxSettings(table, "id", "event_type", "event_key", "tenant_id", "payload",
                "created_at", "notifications", "a", Duration.ofMillis(50), 100, Duration.ofSeconds(30),
                Duration.ofMinutes(1), Duration.ofMinutes(5), 0, "outbox:", JdbcOutboxSettings.StartFrom.EARLIEST,
                Duration.ZERO, horizonColumn);
    }

    @Test
    void horizonColumn_deliversPreallocatedIdsThatCommitAfterHigherOnes_exactlyOnce() {
        JdbcOutboxEventSource source = source(horizonSettings("app.preallocated_outbox", "written_by"));
        // An id taken long before its row is written, as by an ORM id pool.
        long early = jdbc.sql("SELECT nextval('app.preallocated_seq')").query(Long.class).single();
        long later = early + 1;
        jdbc.sql("INSERT INTO app.preallocated_outbox (id, event_type, payload) VALUES (:id, 'ORDER_SHIPPED',"
                + " '{}')").param("id", later).update();

        for (int i = 0; i < 4; i++) {
            source.pollOnce(collect);
        }
        assertThat(handledIds()).containsExactly("outbox:" + later);

        // Now the pre-allocated id is written, below everything already handled.
        jdbc.sql("INSERT INTO app.preallocated_outbox (id, event_type, payload) VALUES (:id, 'ORDER_SHIPPED',"
                + " '{}')").param("id", early).update();
        for (int i = 0; i < 4; i++) {
            source.pollOnce(collect);
        }

        assertThat(handledIds()).containsExactly("outbox:" + later, "outbox:" + early);
        assertThat(marks()).isZero();
    }

    @Test
    void horizonColumn_holdsTheWatermarkForAnOpenTransaction_andDeliversItsRowOnCommit() throws Exception {
        JdbcOutboxEventSource source = source(horizonSettings("app.preallocated_outbox", "written_by"));
        try (Connection open = dataSource.getConnection()) {
            open.setAutoCommit(false);
            try (PreparedStatement insert = open.prepareStatement("INSERT INTO app.preallocated_outbox"
                    + " (event_type, payload) VALUES ('ORDER_SHIPPED', '{\"n\": 1}')")) {
                insert.executeUpdate();
            }
            jdbc.sql("INSERT INTO app.preallocated_outbox (event_type, payload) VALUES ('ORDER_SHIPPED', '{}')")
                    .update();
            for (int i = 0; i < 3; i++) {
                source.pollOnce(collect);
            }
            assertThat(handled).hasSize(1);
            open.commit();
        }
        for (int i = 0; i < 3; i++) {
            source.pollOnce(collect);
        }
        assertThat(handled).hasSize(2);
        assertThat(new HashSet<>(handledIds())).hasSize(2);
    }

    @Test
    void cachedSequenceWithoutHorizonColumn_warnsAtStart() {
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(JdbcOutboxEventSource.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            source(horizonSettings("app.preallocated_outbox", null));
            source(horizonSettings("app.outbox", null));
            source(horizonSettings("app.preallocated_outbox", "written_by"));
        } finally {
            logger.detachAppender(appender);
        }
        assertThat(appender.list).filteredOn(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                .singleElement().extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .asString().contains("app.preallocated_outbox.id caches 50 values").contains("horizon-column");
    }

    @Test
    void manyFailedAttempts_doNotOverflowTheBackoff_andTheBatchGoesOn() {
        insert("ORDER_SHIPPED", null, "{\"n\": 1}");
        insert("ORDER_SHIPPED", null, "{\"n\": 2}");
        jdbc.sql("INSERT INTO " + TABLES.outboxProcessed() + " (consumer, outbox_id, attempts, next_attempt_at)"
                + " VALUES ('notifications', 1, 5000, now() - INTERVAL '1 second')").update();
        EventHandler firstFails = event -> {
            if (event.id().equals("outbox:1")) {
                throw new IllegalStateException("still down");
            }
            handled.add(event);
        };
        JdbcOutboxEventSource source = source(settings("a", 100, Duration.ofSeconds(1), 0));

        assertThat(source.pollOnce(firstFails)).isEqualTo(2);

        assertThat(handledIds()).containsExactly("outbox:2");
        assertThat(jdbc.sql("SELECT attempts FROM " + TABLES.outboxProcessed() + " WHERE outbox_id = 1")
                .query(Integer.class).single()).isEqualTo(5001);
        assertThat(delaySecondsOf(1)).isBetween(290.0, 300.5);
    }

    private static double delaySecondsOf(long outboxId) {
        return jdbc.sql("SELECT EXTRACT(EPOCH FROM next_attempt_at - now()) FROM " + TABLES.outboxProcessed()
                + " WHERE outbox_id = :id").param("id", outboxId).query(Double.class).single();
    }

    @Test
    void anErrorFromTheHandler_failsThatEventOnly_andLaterPollsKeepRunning() {
        AtomicInteger calls = new AtomicInteger();
        EventHandler linkageTrouble = event -> {
            if (event.id().equals("outbox:1") && calls.getAndIncrement() == 0) {
                throw new NoClassDefFoundError("com/example/Missing");
            }
            handled.add(event);
        };
        JdbcOutboxEventSource source = source(settings("a", 100, Duration.ofMillis(200), 0));
        source.start(linkageTrouble);
        try {
            insert("ORDER_SHIPPED", null, "{}");
            await().atMost(Duration.ofSeconds(10)).until(() -> calls.get() >= 1);
            insert("ORDER_SHIPPED", null, "{}");
            await().atMost(Duration.ofSeconds(10)).until(() -> handled.size() == 2);
        } finally {
            source.stop();
        }
        assertThat(handledIds()).containsExactlyInAnyOrder("outbox:1", "outbox:2");
    }
}
