package com.lazydevs.notification.routing.config;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.NotificationService;
import com.lazydevs.notification.api.routing.ChannelGate;
import com.lazydevs.notification.api.routing.ChannelRule;
import com.lazydevs.notification.api.routing.DispatchStore;
import com.lazydevs.notification.api.routing.GateContext;
import com.lazydevs.notification.api.routing.GateKind;
import com.lazydevs.notification.api.routing.GateResult;
import com.lazydevs.notification.api.routing.RecipientResolver;
import com.lazydevs.notification.api.routing.RoutingMode;
import com.lazydevs.notification.api.routing.RoutingRule;
import com.lazydevs.notification.routing.EventRouter;
import com.lazydevs.notification.routing.EventSourceRunner;
import com.lazydevs.notification.routing.RoutingMetrics;
import com.lazydevs.notification.routing.RoutingRules;
import com.lazydevs.notification.routing.dispatch.DispatchAdminService;
import com.lazydevs.notification.routing.dispatch.Dispatcher;
import com.lazydevs.notification.routing.dispatch.InMemoryDispatchStore;
import com.lazydevs.notification.routing.gate.GatePipeline;
import com.lazydevs.notification.routing.metrics.MicrometerRoutingMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.core.annotation.Order;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static com.lazydevs.notification.routing.RoutingFixtures.emailOf;
import static com.lazydevs.notification.routing.RoutingFixtures.orderShipped;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class NotificationRoutingAutoConfigurationTest {

    private static final String RULE = "notification.routing.rules[0].";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(NotificationRoutingAutoConfiguration.class))
            .withUserConfiguration(HostConfiguration.class);

    private static final String[] ORDER_SHIPPED = {
            "notification.routing.enabled=true",
            RULE + "event-type=ORDER_SHIPPED",
            RULE + "max-age=PT24H",
            RULE + "attributes.org-toggleable=true",
            RULE + "channels.email.template-id=order-shipped",
            RULE + "channels.email.gates[0]=quiet-hours",
            RULE + "channels.push.template-id=order-shipped",
            "notification.routing.rules[1].event-type=PAYMENT_FAILED",
            "notification.routing.rules[1].mode=shadow",
            "notification.routing.rules[1].mandatory=true",
            "notification.routing.rules[1].channels.sms.template-id=payment-failed"};

    @Test
    void off_byDefault_registersNothing() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(EventRouter.class);
            assertThat(context).doesNotHaveBean(Dispatcher.class);
            assertThat(context).doesNotHaveBean(DispatchStore.class);
            assertThat(context).doesNotHaveBean(RoutingProperties.class);
        });
    }

    @Test
    void on_bindsTheRules_andWiresRouterDispatcherAndInMemoryStore() {
        runner.withPropertyValues(ORDER_SHIPPED).run(context -> {
            assertThat(context).hasNotFailed();
            RoutingRules rules = context.getBean(RoutingRules.class);
            RoutingRule shipped = rules.find("ORDER_SHIPPED").orElseThrow();
            assertThat(shipped.mode()).isEqualTo(RoutingMode.LIVE);
            assertThat(shipped.maxAge()).isEqualTo(Duration.ofHours(24));
            assertThat(shipped.attributes()).containsEntry("org-toggleable", "true");
            assertThat(shipped.channels().keySet()).containsExactly(Channel.EMAIL, Channel.PUSH);
            assertThat(shipped.channels().get(Channel.EMAIL))
                    .isEqualTo(new ChannelRule("order-shipped", List.of("quiet-hours"), Map.of()));
            RoutingRule failed = rules.find("PAYMENT_FAILED").orElseThrow();
            assertThat(failed.mode()).isEqualTo(RoutingMode.SHADOW);
            assertThat(failed.mandatory()).isTrue();

            assertThat(context).getBean(DispatchStore.class).isInstanceOf(InMemoryDispatchStore.class);
            assertThat(context).hasSingleBean(Dispatcher.class);
            assertThat(context).hasSingleBean(DispatchAdminService.class);
            assertThat(context).hasSingleBean(EventSourceRunner.class);
            assertThat(context.getBean(RoutingMetrics.class)).isSameAs(RoutingMetrics.NOOP);
            assertThat(context.getBean(EventRouter.class).routedEventTypes())
                    .containsExactlyInAnyOrder("ORDER_SHIPPED", "PAYMENT_FAILED");
        });
    }

    @Test
    void switches_fromConfiguration_reachTheGates_evenForUnbracketedEventKeys() {
        runner.withPropertyValues(ORDER_SHIPPED)
                .withPropertyValues("notification.routing.events.ORDER_SHIPPED.enabled=false",
                        "notification.routing.channels.push.enabled=false",
                        "notification.routing.channels.email.max-attempts=7")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    GatePipeline gates = context.getBean(GatePipeline.class);
                    RoutingRule shipped = context.getBean(RoutingRules.class).find("ORDER_SHIPPED").orElseThrow();
                    GateContext email = new GateContext(orderShipped("e-1"), shipped, Channel.EMAIL,
                            shipped.channels().get(Channel.EMAIL), emailOf("u-1", "sam@example.com"));
                    assertThat(gates.evaluate(email).skipReason()).isEqualTo("event-enabled: event disabled");
                    assertThat(NotificationRoutingAutoConfiguration.policy(context.getBean(RoutingProperties.class))
                            .maxAttempts(Channel.EMAIL)).isEqualTo(7);
                });
    }

    @Test
    void withAMeterRegistry_metricsGoToMicrometer() {
        runner.withPropertyValues(ORDER_SHIPPED)
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .run(context -> assertThat(context.getBean(RoutingMetrics.class))
                        .isInstanceOf(MicrometerRoutingMetrics.class));
    }

    @Test
    void withoutMicrometer_theNoOpMetricsAreUsed() {
        runner.withPropertyValues(ORDER_SHIPPED)
                .withClassLoader(new FilteredClassLoader(MeterRegistry.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(RoutingMetrics.class)).isSameAs(RoutingMetrics.NOOP);
                });
    }

    @Test
    void dispatcherCanBeSwitchedOff_inAReplicaThatOnlyRoutes() {
        runner.withPropertyValues(ORDER_SHIPPED)
                .withPropertyValues("notification.routing.dispatch.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(Dispatcher.class);
                    assertThat(context).hasSingleBean(EventRouter.class);
                });
    }

    @Test
    void unknownGate_failsStartup() {
        runner.withPropertyValues(ORDER_SHIPPED)
                .withPropertyValues(RULE + "channels.email.gates[0]=quiet-hour")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context).getFailure().rootCause()
                            .hasMessageContaining("unknown gate 'quiet-hour'");
                });
    }

    @Test
    void blankTemplate_failsStartup() {
        runner.withPropertyValues(ORDER_SHIPPED)
                .withPropertyValues(RULE + "channels.email.template-id=")
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("rule ORDER_SHIPPED, channel email: template-id must not be blank"));
    }

    @Test
    void missingResolver_failsStartupWithWhatToDo() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(NotificationRoutingAutoConfiguration.class))
                .withBean(NotificationService.class, () -> mock(NotificationService.class))
                .withPropertyValues(ORDER_SHIPPED)
                .withPropertyValues(RULE + "channels.email.gates=")
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("needs a RecipientResolver bean"));
    }

    @Test
    void idempotencyWarning_forEveryPolicyButReleaseAll_andForIdempotencyOff() {
        assertThat(NotificationRoutingAutoConfiguration.idempotencyWarning(binder(Map.of()))).isEmpty();
        assertThat(NotificationRoutingAutoConfiguration.idempotencyWarning(binder(Map.of(
                "notification.idempotency.failure-policy", "release-all")))).isEmpty();
        assertThat(NotificationRoutingAutoConfiguration.idempotencyWarning(binder(Map.of(
                "notification.idempotency.failure-policy", "keep")))).get().asString()
                .contains("failure-policy=KEEP").contains(Dispatcher.IDEMPOTENCY_POLICY_BLOCKS_RETRY);
        assertThat(NotificationRoutingAutoConfiguration.idempotencyWarning(binder(Map.of(
                "notification.idempotency.failure-policy", "RELEASE_TRANSIENT")))).get().asString()
                .contains("failure-policy=RELEASE_TRANSIENT");
        assertThat(NotificationRoutingAutoConfiguration.idempotencyWarning(binder(Map.of(
                "notification.idempotency.retry-after-failure", "false")))).get().asString()
                .contains("failure-policy=KEEP");
        assertThat(NotificationRoutingAutoConfiguration.idempotencyWarning(binder(Map.of(
                "notification.idempotency.enabled", "false")))).get().asString()
                .contains("can be sent twice");
    }

    private static org.springframework.boot.context.properties.bind.Binder binder(Map<String, String> values) {
        return new org.springframework.boot.context.properties.bind.Binder(
                new org.springframework.boot.context.properties.source.MapConfigurationPropertySource(values));
    }

    @Test
    void runtimeHints_coverTheRoutingValueTypes_andAreImported() {
        RuntimeHints hints = new RuntimeHints();
        new RoutingRuntimeHints().registerHints(hints, getClass().getClassLoader());

        for (Class<?> type : RoutingRuntimeHints.BOUND_TYPES) {
            assertThat(RuntimeHintsPredicates.reflection().onType(type)).accepts(hints);
        }
        assertThat(NotificationRoutingAutoConfiguration.class.getAnnotation(ImportRuntimeHints.class).value())
                .contains(RoutingRuntimeHints.class);
    }

    @Configuration(proxyBeanMethods = false)
    static class HostConfiguration {

        @Bean
        NotificationService notificationService() {
            return mock(NotificationService.class);
        }

        @Bean
        RecipientResolver recipientResolver() {
            return (event, channel) -> List.of();
        }

        @Bean
        @Order(1)
        ChannelGate quietHours() {
            return new ChannelGate() {
                @Override
                public String id() {
                    return "quiet-hours";
                }

                @Override
                public GateKind kind() {
                    return GateKind.PREFERENCE;
                }

                @Override
                public GateResult evaluate(GateContext context) {
                    return GateResult.allow();
                }
            };
        }
    }
}
