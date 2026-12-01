package com.lazydevs.notification.routing.dispatch;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.NotificationService;
import com.lazydevs.notification.api.channel.EmailProvider;
import com.lazydevs.notification.api.channel.RenderedContent;
import com.lazydevs.notification.api.model.EmailRecipient;
import com.lazydevs.notification.api.model.FailureType;
import com.lazydevs.notification.api.model.NotificationRequest;
import com.lazydevs.notification.api.model.SendResult;
import com.lazydevs.notification.api.routing.DispatchRecord;
import com.lazydevs.notification.api.routing.DispatchStatus;
import com.lazydevs.notification.core.config.NotificationCoreAutoConfiguration;
import com.lazydevs.notification.core.config.NotificationCoreDefaultsAutoConfiguration;
import com.lazydevs.notification.routing.RoutingFixtures.MutableClock;
import com.lazydevs.notification.routing.RoutingMetrics;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static com.lazydevs.notification.routing.RoutingFixtures.T0;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Retries of a dispatch through the real send path under each idempotency
 * failure policy (DD-43): only {@code RELEASE_ALL} lets a retry resend; with
 * {@code KEEP} or {@code RELEASE_TRANSIENT} the dispatch is made dead at once
 * with {@link Dispatcher#IDEMPOTENCY_POLICY_BLOCKS_RETRY} instead of burning
 * its attempts without a send.
 */
class DispatcherIdempotencyPolicyTest {

    static final AtomicInteger CALLS = new AtomicInteger();
    static final Deque<SendResult> ANSWERS = new ArrayDeque<>();

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(NotificationCoreAutoConfiguration.class,
                    NotificationCoreDefaultsAutoConfiguration.class))
            .withUserConfiguration(ProviderConfiguration.class)
            .withPropertyValues("notification.tenants.shop-1.channels.email.providers.flaky.bean-name=flakyEmail");

    private static DispatchRecord pending() {
        return DispatchRecord.builder()
                .id("d1").tenantId("shop-1").eventId("evt-1").eventType("ORDER_SHIPPED").channel(Channel.EMAIL)
                .recipientKey("u-1").recipient(new EmailRecipient("u-1", "sam@example.com", null, null, null, null))
                .templateId("order-shipped")
                .model(Map.of("orderId", "order-42", "firstName", "Sam", "carrier", "ACME Freight"))
                .status(DispatchStatus.PENDING).occurredAt(T0)
                .build();
    }

    /** Two attempts ten minutes apart; returns the dispatch afterwards. */
    private static DispatchRecord twoAttempts(NotificationService service) {
        MutableClock clock = new MutableClock(T0);
        InMemoryDispatchStore store = new InMemoryDispatchStore(100, clock);
        Dispatcher dispatcher = new Dispatcher(store, service, new DispatchPolicy(Map.of(), 5,
                Duration.ofSeconds(10), 2.0, Duration.ofMinutes(1), 0.0, Duration.ofHours(1)),
                new DispatcherSettings(Duration.ofSeconds(1), 10, Duration.ofMinutes(5), "a", "routing"),
                RoutingMetrics.NOOP, clock);
        store.recordAll(List.of(pending()));
        dispatcher.dispatchDue();
        clock.advance(Duration.ofMinutes(10));
        dispatcher.dispatchDue();
        return store.find("d1").orElseThrow();
    }

    private static void answers(SendResult... results) {
        CALLS.set(0);
        ANSWERS.clear();
        ANSWERS.addAll(List.of(results));
    }

    @Test
    void releaseAll_letsTheRetryResend() {
        answers(SendResult.failure("SMTP_421", "busy", FailureType.TRANSIENT), SendResult.success("m-1"));
        runner.run(context -> {
            DispatchRecord record = twoAttempts(context.getBean(NotificationService.class));

            assertThat(record.status()).isEqualTo(DispatchStatus.SENT);
            assertThat(CALLS.get()).isEqualTo(2);
        });
    }

    @Test
    void keep_makesTheRetryDeadAtOnce_withTheReason_insteadOfBurningAttempts() {
        answers(SendResult.failure("SMTP_421", "busy", FailureType.TRANSIENT), SendResult.success("m-1"));
        runner.withPropertyValues("notification.idempotency.failure-policy=keep").run(context -> {
            DispatchRecord record = twoAttempts(context.getBean(NotificationService.class));

            assertThat(record.status()).isEqualTo(DispatchStatus.DEAD);
            assertThat(record.attempts()).isEqualTo(2);
            assertThat(record.lastError()).startsWith(Dispatcher.IDEMPOTENCY_POLICY_BLOCKS_RETRY);
            assertThat(record.lastFailureType()).isEqualTo(FailureType.TRANSIENT);
            assertThat(CALLS.get()).isEqualTo(1);
        });
    }

    @Test
    void releaseTransient_replaysAnUnknownFailure_soTheRetryIsDeadAtOnce_withTheReason() {
        answers(SendResult.failure("ODD", "unclassified", FailureType.UNKNOWN), SendResult.success("m-1"));
        runner.withPropertyValues("notification.idempotency.failure-policy=release-transient").run(context -> {
            DispatchRecord record = twoAttempts(context.getBean(NotificationService.class));

            assertThat(record.status()).isEqualTo(DispatchStatus.DEAD);
            assertThat(record.lastError()).startsWith(Dispatcher.IDEMPOTENCY_POLICY_BLOCKS_RETRY);
            assertThat(record.lastFailureType()).isEqualTo(FailureType.UNKNOWN);
            assertThat(CALLS.get()).isEqualTo(1);
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class ProviderConfiguration {

        @Bean
        EmailProvider flakyEmail() {
            return new EmailProvider() {
                @Override
                public String getProviderName() {
                    return "flaky";
                }

                @Override
                public void configure(Map<String, Object> properties) {
                    // nothing to configure
                }

                @Override
                public SendResult send(NotificationRequest request, RenderedContent content) {
                    CALLS.incrementAndGet();
                    return ANSWERS.isEmpty() ? SendResult.success("m-x") : ANSWERS.poll();
                }
            };
        }
    }
}
