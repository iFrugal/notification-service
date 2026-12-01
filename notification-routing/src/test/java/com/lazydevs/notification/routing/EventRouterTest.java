package com.lazydevs.notification.routing;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.model.SmsRecipient;
import com.lazydevs.notification.api.routing.ChannelGate;
import com.lazydevs.notification.api.routing.ChannelRule;
import com.lazydevs.notification.api.routing.DispatchFilter;
import com.lazydevs.notification.api.routing.DispatchRecord;
import com.lazydevs.notification.api.routing.DispatchStatus;
import com.lazydevs.notification.api.routing.GateContext;
import com.lazydevs.notification.api.routing.GateKind;
import com.lazydevs.notification.api.routing.GateResult;
import com.lazydevs.notification.api.routing.NotificationEvent;
import com.lazydevs.notification.api.routing.RecipientResolver;
import com.lazydevs.notification.api.routing.ResolvedRecipient;
import com.lazydevs.notification.api.routing.RoutingMode;
import com.lazydevs.notification.api.routing.RoutingRule;
import com.lazydevs.notification.routing.dispatch.InMemoryDispatchStore;
import com.lazydevs.notification.routing.gate.ChannelEnabledGate;
import com.lazydevs.notification.routing.gate.EventEnabledGate;
import com.lazydevs.notification.routing.gate.GatePipeline;
import com.lazydevs.notification.routing.gate.ReachableGate;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static com.lazydevs.notification.routing.RoutingFixtures.T0;
import static com.lazydevs.notification.routing.RoutingFixtures.emailAndPush;
import static com.lazydevs.notification.routing.RoutingFixtures.emailOf;
import static com.lazydevs.notification.routing.RoutingFixtures.orderShipped;
import static com.lazydevs.notification.routing.RoutingFixtures.pushOf;
import static com.lazydevs.notification.routing.RoutingFixtures.rule;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EventRouterTest {

    private final InMemoryDispatchStore store = new InMemoryDispatchStore();
    private final List<String> metrics = new ArrayList<>();
    private final RoutingMetrics recordingMetrics = new RoutingMetrics() {
        @Override
        public void event(String outcome) {
            metrics.add("event:" + outcome);
        }

        @Override
        public void decision(Channel channel, DispatchStatus status, String gate) {
            metrics.add("decision:" + channel + ":" + status + ":" + gate);
        }
    };

    /** Email and push for one shopper, a second email recipient without an address. */
    private final RecipientResolver resolver = (event, channel) -> switch (channel) {
        case EMAIL -> List.of(emailOf("u-1", "sam@example.com"), emailOf("u-2", ""));
        case PUSH -> List.of(pushOf("u-1"));
        default -> List.of();
    };

    private final ChannelGate optOut = new ChannelGate() {
        @Override
        public String id() {
            return "opt-out";
        }

        @Override
        public GateKind kind() {
            return GateKind.PREFERENCE;
        }

        @Override
        public GateResult evaluate(GateContext context) {
            return context.channel() == Channel.PUSH ? GateResult.deny("user opted out") : GateResult.allow();
        }

        @Override
        public boolean global() {
            return true;
        }
    };

    private EventRouter router(List<RoutingRule> rules, RecipientResolver resolver, List<ChannelGate> gates) {
        GatePipeline pipeline = new GatePipeline(new ChannelEnabledGate(Map.of()), new EventEnabledGate(Map.of()),
                gates, new ReachableGate());
        AtomicInteger ids = new AtomicInteger();
        return new EventRouter(RoutingRules.ofRules(rules, pipeline.nameableGateIds()), resolver, pipeline, store,
                recordingMetrics, () -> "d-" + ids.incrementAndGet());
    }

    private List<DispatchRecord> recorded() {
        List<DispatchRecord> all = new ArrayList<>(store.list(DispatchFilter.all()));
        all.sort(Comparator.comparing(DispatchRecord::id));
        return all;
    }

    @Test
    void liveRule_recordsOneDecisionPerChannelAndRecipient() {
        EventRouter router = router(List.of(emailAndPush("ORDER_SHIPPED", List.of())), resolver, List.of(optOut));

        router.handle(orderShipped("evt-1"));

        List<DispatchRecord> records = recorded();
        assertThat(records).extracting(DispatchRecord::channel, DispatchRecord::recipientKey, DispatchRecord::status,
                        DispatchRecord::skipReason)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(Channel.EMAIL, "u-1", DispatchStatus.PENDING, null),
                        org.assertj.core.groups.Tuple.tuple(Channel.EMAIL, "u-2", DispatchStatus.SKIPPED,
                                "reachable: no address"),
                        org.assertj.core.groups.Tuple.tuple(Channel.PUSH, "u-1", DispatchStatus.SKIPPED,
                                "opt-out: user opted out"));
        DispatchRecord email = records.getFirst();
        assertThat(email.tenantId()).isEqualTo("shop-1");
        assertThat(email.eventType()).isEqualTo("ORDER_SHIPPED");
        assertThat(email.templateId()).isEqualTo("order-shipped");
        assertThat(email.locale()).isEqualTo("en-GB");
        assertThat(email.model()).containsEntry("orderId", "order-42").containsEntry("firstName", "Sam");
        assertThat(email.occurredAt()).isEqualTo(T0);
        assertThat(email.expiresAt()).isNull();
        assertThat(email.attempts()).isZero();
        assertThat(email.nextAttemptAt()).isNotNull();
        assertThat(metrics).containsExactly(
                "decision:EMAIL:PENDING:none",
                "decision:EMAIL:SKIPPED:reachable",
                "decision:PUSH:SKIPPED:opt-out",
                "event:routed");
    }

    @Test
    void sameEventTwice_recordsTheSameRowsOnce() {
        EventRouter router = router(List.of(emailAndPush("ORDER_SHIPPED", List.of())), resolver, List.of());

        router.handle(orderShipped("evt-1"));
        List<DispatchRecord> first = recorded();
        router.handle(orderShipped("evt-1"));

        assertThat(recorded()).isEqualTo(first);
        assertThat(metrics).endsWith("event:duplicate");
    }

    @Test
    void shadowRule_recordsWhatWouldBeSent_andStillRecordsGateSkips() {
        RoutingRule shadow = rule("ORDER_SHIPPED", RoutingMode.SHADOW, false, null,
                Map.of(Channel.EMAIL, ChannelRule.of("order-shipped")));
        EventRouter router = router(List.of(shadow), resolver, List.of());

        router.handle(orderShipped("evt-1"));

        assertThat(recorded()).extracting(DispatchRecord::status)
                .containsExactly(DispatchStatus.SHADOW, DispatchStatus.SKIPPED);
        assertThat(store.claimDue(10, Duration.ofMinutes(1), "me")).isEmpty();
    }

    @Test
    void mandatoryRule_ignoresThePreferenceGate() {
        Map<Channel, ChannelRule> channels = new LinkedHashMap<>();
        channels.put(Channel.PUSH, ChannelRule.of("password-reset"));
        RoutingRule mandatory = rule("PASSWORD_RESET", RoutingMode.LIVE, true, null, channels);
        EventRouter router = router(List.of(mandatory), resolver, List.of(optOut));

        router.handle(new NotificationEvent("evt-9", "PASSWORD_RESET", null, null, T0, Map.of()));

        assertThat(recorded()).extracting(DispatchRecord::status).containsExactly(DispatchStatus.PENDING);
    }

    @Test
    void maxAge_setsExpiresAtFromOccurredAt() {
        RoutingRule rule = rule("ORDER_SHIPPED", RoutingMode.LIVE, false, Duration.ofHours(2),
                Map.of(Channel.PUSH, ChannelRule.of("order-shipped")));
        EventRouter router = router(List.of(rule), resolver, List.of());

        router.handle(orderShipped("evt-1"));

        assertThat(recorded().getFirst().expiresAt()).isEqualTo(T0.plus(Duration.ofHours(2)));
    }

    @Test
    void noRule_isANoOp() {
        EventRouter router = router(List.of(emailAndPush("ORDER_SHIPPED", List.of())), resolver, List.of());

        router.handle(new NotificationEvent("evt-2", "ORDER_CANCELLED", null, null, T0, Map.of()));

        assertThat(store.size()).isZero();
        assertThat(metrics).containsExactly("event:no_rule");
        assertThat(router.routedEventTypes()).containsExactly("ORDER_SHIPPED");
        assertThat(router.eventTypes()).isEqualTo(Optional.of(Set.of("ORDER_SHIPPED")));
    }

    @Test
    void noRecipients_recordsNothing() {
        EventRouter router = router(List.of(emailAndPush("ORDER_SHIPPED", List.of())), (e, c) -> null, List.of());

        router.handle(orderShipped("evt-1"));

        assertThat(store.size()).isZero();
        assertThat(metrics).containsExactly("event:no_recipients");
    }

    @Test
    void resolverFailure_isThrown_andRecordsNothing_soTheSourceRetriesTheWholeEvent() {
        RecipientResolver failing = (event, channel) -> {
            if (channel == Channel.PUSH) {
                throw new IllegalStateException("directory unavailable");
            }
            return List.of(emailOf("u-1", "sam@example.com"));
        };
        EventRouter router = router(List.of(emailAndPush("ORDER_SHIPPED", List.of())), failing, List.of());

        assertThatThrownBy(() -> router.handle(orderShipped("evt-1"))).hasMessage("directory unavailable");
        assertThat(store.size()).isZero();
        assertThat(metrics).containsExactly("event:failed");
    }

    @Test
    void recipientOfAnotherChannel_failsTheEvent() {
        RecipientResolver wrong = (event, channel) -> List.of(ResolvedRecipient.of("u-1",
                new SmsRecipient("u-1", "+15550100")));
        EventRouter router = router(List.of(emailAndPush("ORDER_SHIPPED", List.of())), wrong, List.of());

        assertThatThrownBy(() -> router.handle(orderShipped("evt-1")))
                .hasMessageContaining("returned a SMS recipient for channel EMAIL");
    }

    @Test
    void sameRecipientKeyTwiceInAChannel_keepsTheFirst() {
        RecipientResolver twice = (event, channel) -> List.of(emailOf("u-1", "first@example.com"),
                emailOf("u-1", "second@example.com"));
        RoutingRule rule = rule("ORDER_SHIPPED", RoutingMode.LIVE, false, null,
                Map.of(Channel.EMAIL, ChannelRule.of("order-shipped")));
        EventRouter router = router(List.of(rule), twice, List.of());

        router.handle(orderShipped("evt-1"));

        assertThat(recorded()).singleElement().satisfies(r -> assertThat(r.recipient())
                .hasFieldOrPropertyWithValue("to", "first@example.com"));
    }
}
