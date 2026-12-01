package com.lazydevs.notification.routing.dispatch;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.model.FailureType;
import com.lazydevs.notification.api.routing.DispatchFailure;
import com.lazydevs.notification.api.routing.DispatchFilter;
import com.lazydevs.notification.api.routing.DispatchRecord;
import com.lazydevs.notification.api.routing.DispatchStatus;
import com.lazydevs.notification.routing.RoutingFixtures.MutableClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static com.lazydevs.notification.routing.RoutingFixtures.T0;
import static com.lazydevs.notification.routing.RoutingFixtures.emailOf;
import static org.assertj.core.api.Assertions.assertThat;

class InMemoryDispatchStoreTest {

    private final MutableClock clock = new MutableClock(T0);
    private final InMemoryDispatchStore store = new InMemoryDispatchStore(5, clock);

    private static DispatchRecord record(String id, String recipientKey, DispatchStatus status) {
        return DispatchRecord.builder().id(id).eventId("evt-1").eventType("ORDER_SHIPPED").channel(Channel.EMAIL)
                .recipientKey(recipientKey).recipient(emailOf(recipientKey, "a@example.com").recipient())
                .templateId("t").model(Map.of()).status(status).occurredAt(T0).build();
    }

    @Test
    void recordAll_insertsOnlyNewKeys_andNeverOverwrites() {
        assertThat(store.recordAll(List.of(record("d1", "u-1", DispatchStatus.PENDING)))).hasSize(1);
        store.claimDue(1, Duration.ofMinutes(1), "a");
        store.markSent("d1", "a", "m-1");

        List<DispatchRecord> again = store.recordAll(List.of(record("d9", "u-1", DispatchStatus.PENDING),
                record("d2", "u-2", DispatchStatus.SKIPPED)));

        assertThat(again).extracting(DispatchRecord::id).containsExactly("d2");
        assertThat(store.find("d1")).get().extracting(DispatchRecord::status).isEqualTo(DispatchStatus.SENT);
        assertThat(store.find("d9")).isEmpty();
        assertThat(store.find("d2").orElseThrow().nextAttemptAt()).isNull();
    }

    @Test
    void claim_leasesToOneOwner_untilTheLeaseRunsOut() {
        store.recordAll(List.of(record("d1", "u-1", DispatchStatus.PENDING)));

        assertThat(store.claimDue(10, Duration.ofMinutes(1), "a")).hasSize(1);
        assertThat(store.claimDue(10, Duration.ofMinutes(1), "b")).isEmpty();
        assertThat(store.markSent("d1", "b", "m")).isFalse();

        clock.advance(Duration.ofMinutes(1));
        List<DispatchRecord> reclaimed = store.claimDue(10, Duration.ofMinutes(1), "b");

        assertThat(reclaimed).singleElement().extracting(DispatchRecord::attempts).isEqualTo(2);
        assertThat(store.markSent("d1", "a", "m")).isFalse();
        assertThat(store.markSent("d1", "b", "m")).isTrue();
    }

    @Test
    void renewLease_onlyForTheCurrentOwnerOfAPendingRecord() {
        store.recordAll(List.of(record("d1", "u-1", DispatchStatus.PENDING)));
        store.claimDue(10, Duration.ofMinutes(1), "a");

        clock.advance(Duration.ofSeconds(50));
        assertThat(store.renewLease("d1", "a", Duration.ofMinutes(1))).isTrue();
        clock.advance(Duration.ofSeconds(50));
        assertThat(store.claimDue(10, Duration.ofMinutes(1), "b")).isEmpty();

        clock.advance(Duration.ofMinutes(1));
        assertThat(store.claimDue(10, Duration.ofMinutes(1), "b")).hasSize(1);
        assertThat(store.renewLease("d1", "a", Duration.ofMinutes(1))).isFalse();
        assertThat(store.renewLease("d1", "b", Duration.ofMinutes(1))).isTrue();
        store.markSent("d1", "b", "m");
        assertThat(store.renewLease("d1", "b", Duration.ofMinutes(1))).isFalse();
        assertThat(store.renewLease("missing", "b", Duration.ofMinutes(1))).isFalse();
    }

    @Test
    void requeue_onlyDeadOrExpired_resetsAttemptsAndExpiry() {
        store.recordAll(List.of(record("d1", "u-1", DispatchStatus.PENDING).toBuilder()
                .expiresAt(T0.plusSeconds(1)).build(), record("d2", "u-2", DispatchStatus.PENDING)));
        store.claimDue(10, Duration.ofMinutes(1), "a");
        store.markExpired("d1", "a");
        store.markDead("d2", "a", new DispatchFailure(FailureType.AMBIGUOUS, "TIMEOUT", null));

        assertThat(store.list(DispatchFilter.ofStatus(DispatchStatus.DEAD))).extracting(DispatchRecord::id)
                .containsExactly("d2");
        assertThat(store.requeue("d1")).isTrue();
        assertThat(store.requeue("d2")).isTrue();
        assertThat(store.requeue("d2")).isFalse();
        assertThat(store.requeue("missing")).isFalse();

        DispatchRecord requeued = store.find("d1").orElseThrow();
        assertThat(requeued.status()).isEqualTo(DispatchStatus.PENDING);
        assertThat(requeued.attempts()).isZero();
        assertThat(requeued.expiresAt()).isNull();
        assertThat(store.claimDue(10, Duration.ofMinutes(1), "a")).hasSize(2);
    }

    @Test
    void purge_deletesOnlyOldTerminalRecords_andBoundEvictsOldestTerminal() {
        store.recordAll(List.of(record("d1", "u-1", DispatchStatus.SKIPPED),
                record("d2", "u-2", DispatchStatus.PENDING)));
        clock.advance(Duration.ofDays(1));

        assertThat(store.purge(T0.plusSeconds(1))).isEqualTo(1);
        assertThat(store.find("d2")).isPresent();

        for (int i = 3; i <= 8; i++) {
            store.recordAll(List.of(record("d" + i, "u-" + i, DispatchStatus.SHADOW)));
        }
        assertThat(store.size()).isEqualTo(5);
        assertThat(store.find("d2")).isPresent();
        assertThat(store.find("d3")).isEmpty();
    }

    @Test
    void list_filtersAndPagesNewestFirst() {
        for (int i = 1; i <= 4; i++) {
            store.recordAll(List.of(record("d" + i, "u-" + i, DispatchStatus.SHADOW)));
        }

        assertThat(store.list(new DispatchFilter(DispatchStatus.SHADOW, null, "ORDER_SHIPPED", "evt-1", 1, 2)))
                .extracting(DispatchRecord::id).containsExactly("d3", "d2");
        assertThat(store.list(new DispatchFilter(null, "other-tenant", null, null, 0, 10))).isEmpty();
    }
}
