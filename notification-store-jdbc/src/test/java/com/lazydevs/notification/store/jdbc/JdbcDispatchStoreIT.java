package com.lazydevs.notification.store.jdbc;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.model.EmailRecipient;
import com.lazydevs.notification.api.model.FailureType;
import com.lazydevs.notification.api.model.PushRecipient;
import com.lazydevs.notification.api.routing.DispatchFailure;
import com.lazydevs.notification.api.routing.DispatchFilter;
import com.lazydevs.notification.api.routing.DispatchRecord;
import com.lazydevs.notification.api.routing.DispatchStatus;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link JdbcDispatchStore} (DD-43) against PostgreSQL: insert-if-absent,
 * claims with {@code SKIP LOCKED} across threads, lease expiry and owner
 * fencing, outcomes, requeue, listing and purge.
 */
@Testcontainers(disabledWithoutDocker = true)
class JdbcDispatchStoreIT {

    private static final JdbcStoreTables TABLES = new JdbcStoreTables("notify", "ns_");
    private static final Instant OCCURRED = Instant.parse("2026-01-15T10:00:00Z");

    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;
    private static JdbcClient jdbc;

    private JdbcDispatchStore store;

    @BeforeAll
    static void startDatabase() {
        postgres = PostgresTestSupport.startPostgres();
        dataSource = PostgresTestSupport.dataSource(postgres);
        jdbc = JdbcClient.create(dataSource);
        jdbc.sql("CREATE SCHEMA notify").update();
        PostgresTestSupport.createTables(jdbc, TABLES);
    }

    @AfterAll
    static void stopDatabase() {
        dataSource.close();
        postgres.stop();
    }

    @BeforeEach
    void setUp() {
        jdbc.sql("TRUNCATE " + TABLES.dispatch()).update();
        store = new JdbcDispatchStore(dataSource, PostgresTestSupport.JSON, TABLES, Duration.ofDays(30));
    }

    private static DispatchRecord pending(String id, String recipientKey) {
        return DispatchRecord.builder()
                .id(id).tenantId("shop-1").eventId("evt-1").eventType("ORDER_SHIPPED").channel(Channel.EMAIL)
                .recipientKey(recipientKey)
                .recipient(new EmailRecipient(recipientKey, recipientKey + "@example.com", List.of(), List.of(),
                        null, "Your order"))
                .templateId("order-shipped").model(Map.of("orderId", "order-42", "items", List.of(1, 2)))
                .locale("en-GB").status(DispatchStatus.PENDING).occurredAt(OCCURRED)
                .expiresAt(OCCURRED.plus(Duration.ofDays(1)))
                .build();
    }

    @Test
    void recordAll_insertsIfAbsent_neverOverwrites_andRoundTripsEveryField() {
        DispatchRecord push = pending("d2", "u-2").toBuilder().channel(Channel.PUSH)
                .recipient(PushRecipient.forUser("u-2", "shop-app")).status(DispatchStatus.SKIPPED)
                .skipReason("opt-out: user opted out").expiresAt(null).build();

        assertThat(store.recordAll(List.of(pending("d1", "u-1"), push))).extracting(DispatchRecord::id)
                .containsExactly("d1", "d2");
        // A redelivered event: new ids, same keys, other content. Nothing changes.
        assertThat(store.recordAll(List.of(pending("d9", "u-1").toBuilder().templateId("other").build()))).isEmpty();

        DispatchRecord email = store.find("d1").orElseThrow();
        assertThat(email.templateId()).isEqualTo("order-shipped");
        assertThat(email.tenantId()).isEqualTo("shop-1");
        assertThat(email.recipient()).isEqualTo(pending("d1", "u-1").recipient());
        assertThat(email.model()).containsEntry("orderId", "order-42").containsEntry("items", List.of(1, 2));
        assertThat(email.locale()).isEqualTo("en-GB");
        assertThat(email.status()).isEqualTo(DispatchStatus.PENDING);
        assertThat(email.attempts()).isZero();
        assertThat(email.nextAttemptAt()).isNotNull();
        assertThat(email.occurredAt()).isEqualTo(OCCURRED);
        assertThat(email.expiresAt()).isEqualTo(OCCURRED.plus(Duration.ofDays(1)));
        assertThat(email.createdAt()).isNotNull();
        assertThat(store.find("d9")).isEmpty();

        DispatchRecord skipped = store.find("d2").orElseThrow();
        assertThat(skipped.recipient()).isEqualTo(PushRecipient.forUser("u-2", "shop-app"));
        assertThat(skipped.skipReason()).isEqualTo("opt-out: user opted out");
        assertThat(skipped.nextAttemptAt()).isNull();
        assertThat(store.claimDue(10, Duration.ofMinutes(1), "a")).extracting(DispatchRecord::id)
                .containsExactly("d1");
    }

    @Test
    void claimDue_acrossThreads_neverHandsOutARowTwice() throws Exception {
        List<DispatchRecord> records = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            records.add(pending("d" + i, "u-" + i));
        }
        store.recordAll(records);

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<List<String>>> results = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            String owner = "replica-" + t;
            Callable<List<String>> claimer = () -> {
                go.await();
                List<String> mine = new ArrayList<>();
                List<DispatchRecord> batch;
                do {
                    batch = store.claimDue(7, Duration.ofMinutes(5), owner);
                    batch.forEach(r -> mine.add(r.id()));
                } while (!batch.isEmpty());
                return mine;
            };
            results.add(pool.submit(claimer));
        }
        go.countDown();
        List<String> all = new ArrayList<>();
        for (Future<List<String>> result : results) {
            all.addAll(result.get());
        }
        pool.shutdown();

        assertThat(all).hasSize(200);
        assertThat(new HashSet<>(all)).hasSize(200);
        assertThat(jdbc.sql("SELECT count(*) FROM " + TABLES.dispatch() + " WHERE attempts = 1")
                .query(Integer.class).single()).isEqualTo(200);
    }

    @Test
    void expiredLease_isClaimableAgain_andOnlyTheCurrentOwnerWritesTheOutcome() {
        store.recordAll(List.of(pending("d1", "u-1")));
        assertThat(store.claimDue(10, Duration.ofMinutes(5), "a")).hasSize(1);
        assertThat(store.claimDue(10, Duration.ofMinutes(5), "b")).isEmpty();

        jdbc.sql("UPDATE " + TABLES.dispatch() + " SET lease_until = now() - INTERVAL '1 second'").update();
        List<DispatchRecord> reclaimed = store.claimDue(10, Duration.ofMinutes(5), "b");

        assertThat(reclaimed).singleElement().extracting(DispatchRecord::attempts).isEqualTo(2);
        assertThat(store.markSent("d1", "a", "msg-a")).isFalse();
        assertThat(store.markSent("d1", "b", "msg-b")).isTrue();
        assertThat(store.markSent("d1", "b", "msg-c")).isFalse();
        DispatchRecord sent = store.find("d1").orElseThrow();
        assertThat(sent.status()).isEqualTo(DispatchStatus.SENT);
        assertThat(sent.providerMessageId()).isEqualTo("msg-b");
        assertThat(sent.nextAttemptAt()).isNull();
    }

    @Test
    void renewLease_extendsOnlyTheCurrentOwnersLease() {
        store.recordAll(List.of(pending("d1", "u-1")));
        store.claimDue(10, Duration.ofMinutes(5), "a");
        jdbc.sql("UPDATE " + TABLES.dispatch() + " SET lease_until = now() + INTERVAL '1 second'").update();

        assertThat(store.renewLease("d1", "a", Duration.ofMinutes(5))).isTrue();
        assertThat(jdbc.sql("SELECT lease_until > now() + INTERVAL '4 minutes' FROM " + TABLES.dispatch())
                .query(Boolean.class).single()).isTrue();

        jdbc.sql("UPDATE " + TABLES.dispatch() + " SET lease_until = now() - INTERVAL '1 second'").update();
        assertThat(store.claimDue(10, Duration.ofMinutes(5), "b")).hasSize(1);
        assertThat(store.renewLease("d1", "a", Duration.ofMinutes(5))).isFalse();
        assertThat(store.renewLease("d1", "b", Duration.ofMinutes(5))).isTrue();
        store.markSent("d1", "b", "m");
        assertThat(store.renewLease("d1", "b", Duration.ofMinutes(5))).isFalse();
    }

    @Test
    void retry_deadExpiredSkipped_outcomes() {
        store.recordAll(List.of(pending("d1", "u-1"), pending("d2", "u-2"), pending("d3", "u-3"),
                pending("d4", "u-4")));
        store.claimDue(10, Duration.ofMinutes(5), "a");
        Instant later = Instant.now().plus(Duration.ofHours(1)).truncatedTo(ChronoUnit.MICROS);

        assertThat(store.markRetry("d1", "a", later,
                new DispatchFailure(FailureType.TRANSIENT, "SMTP_421", "try later"))).isTrue();
        assertThat(store.markDead("d2", "a", new DispatchFailure(FailureType.AMBIGUOUS, "READ_TIMEOUT", null)))
                .isTrue();
        assertThat(store.markExpired("d3", "a")).isTrue();
        assertThat(store.markSkipped("d4", "a", "no-devices: NO_DEVICES")).isTrue();

        DispatchRecord retry = store.find("d1").orElseThrow();
        assertThat(retry.status()).isEqualTo(DispatchStatus.PENDING);
        assertThat(retry.nextAttemptAt()).isEqualTo(later);
        assertThat(retry.lastFailureType()).isEqualTo(FailureType.TRANSIENT);
        assertThat(retry.lastError()).isEqualTo("SMTP_421: try later");
        assertThat(store.claimDue(10, Duration.ofMinutes(5), "a")).isEmpty();
        assertThat(store.find("d2").orElseThrow().lastFailureType()).isEqualTo(FailureType.AMBIGUOUS);
        assertThat(store.find("d3").orElseThrow().status()).isEqualTo(DispatchStatus.EXPIRED);
        assertThat(store.find("d4").orElseThrow().skipReason()).isEqualTo("no-devices: NO_DEVICES");
    }

    @Test
    void requeue_deadOrExpiredOnly_resetsAttemptsAndExpiry() {
        store.recordAll(List.of(pending("d1", "u-1"), pending("d2", "u-2"), pending("d3", "u-3")));
        store.claimDue(10, Duration.ofMinutes(5), "a");
        store.markDead("d1", "a", new DispatchFailure(FailureType.PERMANENT, "SMTP_550", null));
        store.markExpired("d2", "a");
        store.markSent("d3", "a", "m");

        assertThat(store.requeue("d1")).isTrue();
        assertThat(store.requeue("d2")).isTrue();
        assertThat(store.requeue("d3")).isFalse();
        assertThat(store.requeue("d1")).isFalse();
        assertThat(store.requeue("missing")).isFalse();

        DispatchRecord requeued = store.find("d2").orElseThrow();
        assertThat(requeued.status()).isEqualTo(DispatchStatus.PENDING);
        assertThat(requeued.attempts()).isZero();
        assertThat(requeued.expiresAt()).isNull();
        assertThat(store.claimDue(10, Duration.ofMinutes(5), "b")).extracting(DispatchRecord::id)
                .containsExactlyInAnyOrder("d1", "d2");
    }

    @Test
    void list_filtersByStatusTenantTypeAndEvent_newestFirst() {
        store.recordAll(List.of(pending("d1", "u-1")));
        store.recordAll(List.of(pending("d2", "u-2").toBuilder().tenantId(null).build()));
        store.recordAll(List.of(pending("d3", "u-3").toBuilder().eventId("evt-2").eventType("PAYMENT_FAILED")
                .status(DispatchStatus.SHADOW).build()));

        assertThat(store.list(DispatchFilter.all())).extracting(DispatchRecord::id).containsExactly("d3", "d2", "d1");
        assertThat(store.list(DispatchFilter.ofStatus(DispatchStatus.SHADOW))).extracting(DispatchRecord::id)
                .containsExactly("d3");
        assertThat(store.list(new DispatchFilter(null, "shop-1", "ORDER_SHIPPED", "evt-1", 0, 10)))
                .extracting(DispatchRecord::id).containsExactly("d1");
        assertThat(store.list(new DispatchFilter(null, null, null, null, 1, 1))).extracting(DispatchRecord::id)
                .containsExactly("d2");
    }

    @Test
    void purge_deletesOnlyFinishedRowsPastRetention() {
        store.recordAll(List.of(pending("d1", "u-1"), pending("d2", "u-2"),
                pending("d3", "u-3").toBuilder().status(DispatchStatus.SHADOW).build()));
        store.claimDue(1, Duration.ofMinutes(5), "a").forEach(r -> store.markSent(r.id(), "a", "m"));
        jdbc.sql("UPDATE " + TABLES.dispatch() + " SET updated_at = now() - INTERVAL '40 days'").update();

        // purgeExpired (the purge scheduler's entry point) uses the retention: 30 days.
        assertThat(store.purgeExpired(1)).isEqualTo(1);
        assertThat(store.purgeExpired(10)).isEqualTo(1);
        assertThat(store.purgeExpired(10)).isZero();
        Set<String> left = new HashSet<>(store.list(DispatchFilter.all()).stream().map(DispatchRecord::id).toList());
        assertThat(left).hasSize(1);
        assertThat(store.find(left.iterator().next()).orElseThrow().status()).isEqualTo(DispatchStatus.PENDING);

        store.recordAll(List.of(pending("d4", "u-4").toBuilder().status(DispatchStatus.SKIPPED).build()));
        assertThat(store.purge(Instant.now().minusSeconds(60))).isZero();
        assertThat(store.purge(Instant.now().plusSeconds(60))).isEqualTo(1);
    }

    @Test
    void purger_coversTheDispatchStore() {
        store.recordAll(List.of(pending("d1", "u-1").toBuilder().status(DispatchStatus.SHADOW).build()));
        jdbc.sql("UPDATE " + TABLES.dispatch() + " SET updated_at = now() - INTERVAL '40 days'").update();

        assertThat(new JdbcStorePurger(List.of(store), 100).purgeAll()).isEqualTo(1);
    }
}
