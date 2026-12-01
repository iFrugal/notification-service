package com.lazydevs.notification.routing.dispatch;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.NotificationService;
import com.lazydevs.notification.api.exception.IdempotencyInProgressException;
import com.lazydevs.notification.api.exception.RateLimitExceededException;
import com.lazydevs.notification.api.exception.TemplateNotFoundException;
import com.lazydevs.notification.api.model.FailureType;
import com.lazydevs.notification.api.model.NotificationRequest;
import com.lazydevs.notification.api.model.NotificationResponse;
import com.lazydevs.notification.api.push.PushTargeting;
import com.lazydevs.notification.api.routing.DispatchRecord;
import com.lazydevs.notification.api.routing.DispatchStatus;
import com.lazydevs.notification.routing.RoutingFixtures.MutableClock;
import com.lazydevs.notification.routing.RoutingMetrics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import static com.lazydevs.notification.routing.RoutingFixtures.T0;
import static com.lazydevs.notification.routing.RoutingFixtures.emailOf;
import static org.assertj.core.api.Assertions.assertThat;

class DispatcherTest {

    private static final String OWNER = "replica-a";

    private final MutableClock clock = new MutableClock(T0);
    private final InMemoryDispatchStore store = new InMemoryDispatchStore(100, clock);
    private final List<NotificationRequest> sent = new ArrayList<>();
    private final List<String> outcomes = new ArrayList<>();
    private Function<NotificationRequest, NotificationResponse> answer;

    /** Policy without jitter so delays are exact: 10 s doubling, 3 attempts on email. */
    private final DispatchPolicy policy = new DispatchPolicy(Map.of(Channel.EMAIL, 3), 5, Duration.ofSeconds(10),
            2.0, Duration.ofMinutes(10), 0.0, Duration.ofHours(1));

    private Dispatcher dispatcher;

    @BeforeEach
    void setUp() {
        NotificationService service = new StubService();
        RoutingMetrics metrics = new RoutingMetrics() {
            @Override
            public void dispatch(Channel channel, String outcome) {
                outcomes.add(outcome);
            }
        };
        dispatcher = new Dispatcher(store, service, policy,
                new DispatcherSettings(Duration.ofSeconds(1), 10, Duration.ofMinutes(5), OWNER, "routing"),
                metrics, clock);
    }

    private DispatchRecord pending(String id, Instant expiresAt) {
        return DispatchRecord.builder()
                .id(id).tenantId("shop-1").eventId("evt-1").eventType("ORDER_SHIPPED").channel(Channel.EMAIL)
                .recipientKey("u-" + id).recipient(emailOf("u-" + id, "sam@example.com").recipient())
                .templateId("order-shipped").model(Map.of("orderId", "order-42")).locale("en-GB")
                .status(DispatchStatus.PENDING).occurredAt(T0).expiresAt(expiresAt)
                .build();
    }

    private DispatchRecord stored(String id) {
        return store.find(id).orElseThrow();
    }

    private static NotificationResponse failed(NotificationRequest request, String code, FailureType type,
                                               Duration retryAfter) {
        return NotificationResponse.failed(request, "smtp", code, "failure for sam@example.com", T0)
                .withFailureType(type).withRetryAfter(retryAfter);
    }

    @Test
    void success_isSent_withTheProviderMessageId_andTheRequestCarriesTheDispatch() {
        store.recordAll(List.of(pending("d1", null)));
        answer = request -> NotificationResponse.sent(request, "smtp", "msg-1", T0, T0);

        assertThat(dispatcher.dispatchDue()).isEqualTo(1);

        DispatchRecord record = stored("d1");
        assertThat(record.status()).isEqualTo(DispatchStatus.SENT);
        assertThat(record.providerMessageId()).isEqualTo("msg-1");
        assertThat(record.attempts()).isEqualTo(1);
        assertThat(outcomes).containsExactly(Dispatcher.SENT);
        NotificationRequest request = sent.getFirst();
        assertThat(request.getIdempotencyKey()).isEqualTo("evt-1:EMAIL:u-d1");
        assertThat(request.getTenantId()).isEqualTo("shop-1");
        assertThat(request.getCallerId()).isEqualTo("routing");
        assertThat(request.getNotificationType()).isEqualTo("ORDER_SHIPPED");
        assertThat(request.getTemplateId()).isEqualTo("order-shipped");
        assertThat(request.getTemplateData()).containsEntry("orderId", "order-42");
        assertThat(request.getMetadata()).containsEntry("eventId", "evt-1").containsEntry("dispatchId", "d1")
                .containsEntry("locale", "en-GB");
        assertThat(request.getCorrelationId()).isEqualTo("evt-1");
    }

    @Test
    void transientFailure_withRetryAfter_isRetriedNoSoonerThanTheHint() {
        store.recordAll(List.of(pending("d1", null)));
        answer = request -> failed(request, "SMTP_421", FailureType.TRANSIENT, Duration.ofSeconds(90));

        dispatcher.dispatchDue();

        DispatchRecord record = stored("d1");
        assertThat(record.status()).isEqualTo(DispatchStatus.PENDING);
        assertThat(record.nextAttemptAt()).isEqualTo(T0.plusSeconds(90));
        assertThat(record.lastFailureType()).isEqualTo(FailureType.TRANSIENT);
        assertThat(record.lastError()).startsWith("SMTP_421: ").doesNotContain("sam@example.com");
        assertThat(outcomes).containsExactly(Dispatcher.RETRY);

        // Not due before the hint; due after it.
        clock.advance(Duration.ofSeconds(89));
        assertThat(dispatcher.dispatchDue()).isZero();
        clock.advance(Duration.ofSeconds(1));
        answer = request -> NotificationResponse.sent(request, "smtp", "msg-2", T0, T0);
        assertThat(dispatcher.dispatchDue()).isEqualTo(1);
        assertThat(stored("d1").status()).isEqualTo(DispatchStatus.SENT);
        assertThat(stored("d1").attempts()).isEqualTo(2);
    }

    @Test
    void transientFailure_withoutHint_backsOffExponentially() {
        store.recordAll(List.of(pending("d1", null)));
        answer = request -> failed(request, "SMTP_421", FailureType.TRANSIENT, null);

        dispatcher.dispatchDue();
        assertThat(stored("d1").nextAttemptAt()).isEqualTo(T0.plusSeconds(10));
        clock.advance(Duration.ofSeconds(10));
        dispatcher.dispatchDue();
        assertThat(stored("d1").nextAttemptAt()).isEqualTo(T0.plusSeconds(10 + 20));
    }

    @Test
    void transientFailure_onTheLastAttempt_isDead() {
        store.recordAll(List.of(pending("d1", null)));
        answer = request -> failed(request, "SMTP_421", FailureType.TRANSIENT, null);

        for (int i = 0; i < 3; i++) {
            dispatcher.dispatchDue();
            clock.advance(Duration.ofMinutes(10));
        }

        DispatchRecord record = stored("d1");
        assertThat(record.status()).isEqualTo(DispatchStatus.DEAD);
        assertThat(record.attempts()).isEqualTo(3);
        assertThat(record.lastFailureType()).isEqualTo(FailureType.TRANSIENT);
        assertThat(outcomes).containsExactly(Dispatcher.RETRY, Dispatcher.RETRY, Dispatcher.DEAD);
        assertThat(sent).hasSize(3);
    }

    @Test
    void unknownFailure_isRetriedLikeTransient() {
        store.recordAll(List.of(pending("d1", null)));
        answer = request -> failed(request, "X", null, null);

        dispatcher.dispatchDue();

        assertThat(stored("d1").status()).isEqualTo(DispatchStatus.PENDING);
        assertThat(stored("d1").lastFailureType()).isEqualTo(FailureType.UNKNOWN);
    }

    @Test
    void permanentFailure_isDeadAtOnce() {
        store.recordAll(List.of(pending("d1", null)));
        answer = request -> failed(request, "SMTP_550", FailureType.PERMANENT, null);

        dispatcher.dispatchDue();

        assertThat(stored("d1").status()).isEqualTo(DispatchStatus.DEAD);
        assertThat(stored("d1").lastFailureType()).isEqualTo(FailureType.PERMANENT);
        assertThat(sent).hasSize(1);
    }

    @Test
    void ambiguousFailure_isDeadWithThatType_andNeverRetried() {
        store.recordAll(List.of(pending("d1", null)));
        answer = request -> failed(request, "READ_TIMEOUT", FailureType.AMBIGUOUS, Duration.ofSeconds(5));

        dispatcher.dispatchDue();
        clock.advance(Duration.ofHours(1));
        dispatcher.dispatchDue();

        assertThat(stored("d1").status()).isEqualTo(DispatchStatus.DEAD);
        assertThat(stored("d1").lastFailureType()).isEqualTo(FailureType.AMBIGUOUS);
        assertThat(sent).hasSize(1);
    }

    @Test
    void rateLimited_isRetriedAfterTheLimitersHint() {
        store.recordAll(List.of(pending("d1", null)));
        answer = request -> {
            throw new RateLimitExceededException("shop-1", "routing", "EMAIL", Duration.ofMinutes(2));
        };

        dispatcher.dispatchDue();

        assertThat(stored("d1").status()).isEqualTo(DispatchStatus.PENDING);
        assertThat(stored("d1").nextAttemptAt()).isEqualTo(T0.plus(Duration.ofMinutes(2)));
        assertThat(stored("d1").lastError()).startsWith("RATE_LIMIT_EXCEEDED");
    }

    @Test
    void sameKeyInProgressElsewhere_isRetried() {
        store.recordAll(List.of(pending("d1", null)));
        answer = request -> {
            throw new IdempotencyInProgressException("n-1");
        };

        dispatcher.dispatchDue();

        assertThat(stored("d1").status()).isEqualTo(DispatchStatus.PENDING);
        assertThat(stored("d1").lastFailureType()).isEqualTo(FailureType.TRANSIENT);
    }

    @Test
    void sendPathRefusal_isDead() {
        store.recordAll(List.of(pending("d1", null)));
        answer = request -> {
            throw new TemplateNotFoundException("order-shipped");
        };

        dispatcher.dispatchDue();

        assertThat(stored("d1").status()).isEqualTo(DispatchStatus.DEAD);
        assertThat(stored("d1").lastFailureType()).isEqualTo(FailureType.PERMANENT);
    }

    @Test
    void unexpectedThrow_isRetried() {
        store.recordAll(List.of(pending("d1", null)));
        answer = request -> {
            throw new IllegalStateException("boom");
        };

        dispatcher.dispatchDue();

        assertThat(stored("d1").status()).isEqualTo(DispatchStatus.PENDING);
        assertThat(stored("d1").lastFailureType()).isEqualTo(FailureType.UNKNOWN);
        assertThat(stored("d1").lastError()).isEqualTo("IllegalStateException: boom");
    }

    @Test
    void anErrorFromTheSendPath_isRetried_andLaterPollsKeepRunning() {
        store.recordAll(List.of(pending("d1", null)));
        answer = request -> {
            throw new NoClassDefFoundError("com/example/Missing");
        };

        dispatcher.dispatchDue();

        assertThat(stored("d1").status()).isEqualTo(DispatchStatus.PENDING);
        assertThat(stored("d1").lastError()).startsWith("NoClassDefFoundError");

        InMemoryDispatchStore live = new InMemoryDispatchStore();
        List<String> delivered = new java.util.concurrent.CopyOnWriteArrayList<>();
        Dispatcher scheduled = new Dispatcher(live, new StubService(), policy,
                new DispatcherSettings(Duration.ofMillis(20), 10, Duration.ofMinutes(5), OWNER, "routing"),
                RoutingMetrics.NOOP, java.time.Clock.systemUTC());
        answer = request -> {
            if ("d1".equals(request.getMetadata().get("dispatchId"))) {
                throw new NoClassDefFoundError("com/example/Missing");
            }
            delivered.add(request.getMetadata().get("dispatchId"));
            return NotificationResponse.sent(request, "smtp", "msg", T0, T0);
        };
        live.recordAll(List.of(pending("d1", null)));
        scheduled.start();
        try {
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5))
                    .until(() -> live.find("d1").orElseThrow().attempts() >= 1);
            live.recordAll(List.of(pending("d2", null)));
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> delivered.contains("d2"));
        } finally {
            scheduled.stop();
        }
    }

    @Test
    void pastMaxAge_isExpired_withoutSending() {
        store.recordAll(List.of(pending("d1", T0.plusSeconds(60))));
        clock.advance(Duration.ofSeconds(60));
        answer = request -> NotificationResponse.sent(request, "smtp", "msg-1", T0, T0);

        dispatcher.dispatchDue();

        assertThat(stored("d1").status()).isEqualTo(DispatchStatus.EXPIRED);
        assertThat(sent).isEmpty();
        assertThat(outcomes).containsExactly(Dispatcher.EXPIRED);
    }

    @Test
    void pushUserWithoutDevices_isSkipped_notDead() {
        store.recordAll(List.of(pending("d1", null)));
        answer = request -> NotificationResponse.failed(request, null, PushTargeting.NO_DEVICES, "no devices", T0)
                .withFailureType(FailureType.PERMANENT);

        dispatcher.dispatchDue();

        assertThat(stored("d1").status()).isEqualTo(DispatchStatus.SKIPPED);
        assertThat(stored("d1").skipReason()).isEqualTo("no-devices: NO_DEVICES");
    }

    @Test
    void outcomeOfALostLease_isNotWritten() {
        store.recordAll(List.of(pending("d1", null)));
        // While this replica sends, its lease runs out and another replica claims and sends.
        answer = request -> {
            clock.advance(Duration.ofMinutes(6));
            assertThat(store.claimDue(10, Duration.ofMinutes(5), "replica-b")).hasSize(1);
            return NotificationResponse.sent(request, "smtp", "msg-a", T0, T0);
        };

        dispatcher.dispatchDue();

        assertThat(outcomes).containsExactly(Dispatcher.LEASE_LOST);
        assertThat(stored("d1").status()).isEqualTo(DispatchStatus.PENDING);
        assertThat(store.markSent("d1", "replica-b", "msg-b")).isTrue();
        assertThat(stored("d1").providerMessageId()).isEqualTo("msg-b");
    }

    @Test
    void recordReclaimedWhileEarlierOnesWereSent_isSkipped_notSentTwice() {
        store.recordAll(List.of(pending("d1", null), pending("d2", null)));
        // The first send outlasts the batch lease; replica-b claims what it finds, including d2.
        answer = request -> {
            if ("d1".equals(request.getMetadata().get("dispatchId"))) {
                clock.advance(Duration.ofMinutes(6));
                assertThat(store.claimDue(10, Duration.ofMinutes(5), "replica-b")).isNotEmpty();
            }
            return NotificationResponse.sent(request, "smtp", "msg", T0, T0);
        };

        assertThat(dispatcher.dispatchDue()).isEqualTo(2);

        assertThat(sent).extracting(r -> r.getMetadata().get("dispatchId")).containsExactly("d1");
        assertThat(outcomes).containsExactly(Dispatcher.LEASE_LOST, Dispatcher.LEASE_LOST);
        assertThat(store.markSent("d2", "replica-b", "msg-b")).isTrue();
    }

    @Test
    void longKey_isHashed_toFitTheSendPath() {
        DispatchRecord record = pending("d1", null).toBuilder().recipientKey("k".repeat(300)).build();

        String key = Dispatcher.idempotencyKey(record);

        assertThat(key).startsWith("sha256:").hasSize(7 + 64);
        assertThat(Dispatcher.idempotencyKey(record)).isEqualTo(key);
        assertThat(Dispatcher.idempotencyKey(pending("d1", null))).isEqualTo("evt-1:EMAIL:u-d1");
    }

    @Test
    void retryDelay_neverExceedsMaxRetryAfter_norFallsBelowBackoff() {
        assertThat(policy.retryDelay(1, Duration.ofDays(3))).isEqualTo(Duration.ofHours(1));
        assertThat(policy.retryDelay(3, Duration.ofSeconds(1))).isEqualTo(Duration.ofSeconds(40));
        assertThat(policy.retryDelay(10, null)).isEqualTo(Duration.ofMinutes(10));
        assertThat(policy.maxAttempts(Channel.EMAIL)).isEqualTo(3);
        assertThat(policy.maxAttempts(Channel.PUSH)).isEqualTo(5);
    }

    private final class StubService implements NotificationService {

        @Override
        public NotificationResponse send(NotificationRequest request) {
            sent.add(request);
            return answer.apply(request);
        }

        @Override
        public CompletableFuture<NotificationResponse> sendAsync(NotificationRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<NotificationResponse> sendBatch(List<NotificationRequest> requests) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CompletableFuture<List<NotificationResponse>> sendBatchAsync(List<NotificationRequest> requests) {
            throw new UnsupportedOperationException();
        }
    }
}
