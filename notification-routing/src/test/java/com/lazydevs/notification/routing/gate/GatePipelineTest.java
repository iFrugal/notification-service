package com.lazydevs.notification.routing.gate;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.model.EmailRecipient;
import com.lazydevs.notification.api.model.PushRecipient;
import com.lazydevs.notification.api.model.SmsRecipient;
import com.lazydevs.notification.api.model.WhatsAppRecipient;
import com.lazydevs.notification.api.routing.ChannelGate;
import com.lazydevs.notification.api.routing.ChannelRule;
import com.lazydevs.notification.api.routing.GateContext;
import com.lazydevs.notification.api.routing.GateKind;
import com.lazydevs.notification.api.routing.GateResult;
import com.lazydevs.notification.api.routing.ResolvedRecipient;
import com.lazydevs.notification.api.routing.RoutingMode;
import com.lazydevs.notification.api.routing.RoutingRule;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.lazydevs.notification.routing.RoutingFixtures.emailOf;
import static com.lazydevs.notification.routing.RoutingFixtures.orderShipped;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatePipelineTest {

    private final List<String> calls = new ArrayList<>();

    /** A gate that records its call and answers as told. */
    private ChannelGate gate(String id, GateKind kind, boolean global, boolean allow) {
        return new ChannelGate() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public GateKind kind() {
                return kind;
            }

            @Override
            public GateResult evaluate(GateContext context) {
                calls.add(id);
                return allow ? GateResult.allow() : GateResult.deny(id + " says no");
            }

            @Override
            public boolean global() {
                return global;
            }
        };
    }

    private ChannelGate recording(ChannelGate delegate) {
        return new ChannelGate() {
            @Override
            public String id() {
                return delegate.id();
            }

            @Override
            public GateKind kind() {
                return delegate.kind();
            }

            @Override
            public GateResult evaluate(GateContext context) {
                calls.add(delegate.id());
                return delegate.evaluate(context);
            }
        };
    }

    private GatePipeline pipeline(Map<Channel, Boolean> channels, Map<String, Boolean> events,
                                  List<ChannelGate> gates) {
        return new GatePipeline(recording(new ChannelEnabledGate(channels)), recording(new EventEnabledGate(events)),
                gates, recording(new ReachableGate()));
    }

    private static GateContext context(boolean mandatory, List<String> named, ResolvedRecipient recipient) {
        ChannelRule channelRule = new ChannelRule("order-shipped", named, Map.of());
        RoutingRule rule = new RoutingRule("ORDER_SHIPPED", RoutingMode.LIVE, mandatory, null,
                Map.of("org-toggleable", true), Map.of(Channel.EMAIL, channelRule));
        return new GateContext(orderShipped("e-1"), rule, Channel.EMAIL, channelRule, recipient);
    }

    @Test
    void order_builtInSwitches_globalsInOrder_namedInRuleOrder_reachableLast() {
        GatePipeline pipeline = pipeline(Map.of(), Map.of(), List.of(
                gate("org-policy", GateKind.POLICY, true, true),
                gate("named-b", GateKind.POLICY, false, true),
                gate("consent", GateKind.PREFERENCE, true, true),
                gate("named-a", GateKind.PREFERENCE, false, true)));

        GateDecision decision = pipeline.evaluate(context(false, List.of("named-a", "named-b"),
                emailOf("u-1", "sam@example.com")));

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.skipReason()).isNull();
        assertThat(calls).containsExactly(GatePipeline.CHANNEL_ENABLED, GatePipeline.EVENT_ENABLED,
                "org-policy", "consent", "named-a", "named-b", GatePipeline.REACHABLE);
    }

    @Test
    void firstDenyWins_andLaterGatesDoNotRun() {
        GatePipeline pipeline = pipeline(Map.of(), Map.of(), List.of(
                gate("org-policy", GateKind.POLICY, true, false),
                gate("named-a", GateKind.POLICY, false, false)));

        GateDecision decision = pipeline.evaluate(context(false, List.of("named-a"),
                emailOf("u-1", "sam@example.com")));

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.gateId()).isEqualTo("org-policy");
        assertThat(decision.skipReason()).isEqualTo("org-policy: org-policy says no");
        assertThat(calls).containsExactly(GatePipeline.CHANNEL_ENABLED, GatePipeline.EVENT_ENABLED, "org-policy");
    }

    @Test
    void disabledChannel_isDeniedBeforeAnyOtherGate() {
        GatePipeline pipeline = pipeline(Map.of(Channel.EMAIL, false), Map.of(), List.of(
                gate("org-policy", GateKind.POLICY, true, false)));

        GateDecision decision = pipeline.evaluate(context(false, List.of(), emailOf("u-1", "sam@example.com")));

        assertThat(decision.skipReason()).isEqualTo("channel-enabled: channel disabled");
        assertThat(calls).containsExactly(GatePipeline.CHANNEL_ENABLED);
    }

    @Test
    void disabledEvent_matchesTheTypeAsSpringBindsUnbracketedKeys() {
        // An unbracketed YAML key ORDER_SHIPPED binds as ORDERSHIPPED; it still switches the event off.
        GatePipeline pipeline = pipeline(Map.of(Channel.EMAIL, true), Map.of("ORDERSHIPPED", false), List.of());

        GateDecision decision = pipeline.evaluate(context(false, List.of(), emailOf("u-1", "sam@example.com")));

        assertThat(decision.skipReason()).isEqualTo("event-enabled: event disabled");
        assertThat(new EventEnabledGate(Map.of("order-shipped", false)).isEnabled("ORDER_SHIPPED")).isFalse();
        assertThat(new EventEnabledGate(Map.of("[ORDER_SHIPPED]", true)).isEnabled("ORDER_SHIPPED")).isTrue();
        assertThat(new EventEnabledGate(Map.of("PAYMENT_FAILED", false)).isEnabled("ORDER_SHIPPED")).isTrue();
    }

    @Test
    void mandatoryRule_skipsPreferenceGates_butNeverPolicyGates() {
        GatePipeline pipeline = pipeline(Map.of(), Map.of(), List.of(
                gate("unsubscribed", GateKind.PREFERENCE, true, false),
                gate("org-policy", GateKind.POLICY, false, false)));

        GateDecision optional = pipeline.evaluate(context(false, List.of("org-policy"),
                emailOf("u-1", "sam@example.com")));
        calls.clear();
        GateDecision mandatory = pipeline.evaluate(context(true, List.of("org-policy"),
                emailOf("u-1", "sam@example.com")));

        assertThat(optional.gateId()).isEqualTo("unsubscribed");
        assertThat(mandatory.gateId()).isEqualTo("org-policy");
        assertThat(calls).doesNotContain("unsubscribed");
    }

    @Test
    void namedGateThatIsAlsoGlobal_runsOnce() {
        GatePipeline pipeline = pipeline(Map.of(), Map.of(), List.of(gate("org-policy", GateKind.POLICY, true, true)));

        pipeline.evaluate(context(false, List.of("org-policy"), emailOf("u-1", "sam@example.com")));

        assertThat(calls).containsOnlyOnce("org-policy");
        assertThat(pipeline.nameableGateIds()).containsExactly("org-policy");
    }

    @Test
    void reachable_deniesARecipientWithoutAnAddressForItsChannel() {
        GatePipeline pipeline = pipeline(Map.of(), Map.of(), List.of());

        GateDecision noEmail = pipeline.evaluate(context(false, List.of(), emailOf("u-1", " ")));

        assertThat(noEmail.skipReason()).isEqualTo("reachable: no address");
        assertThat(ReachableGate.reachable(new SmsRecipient("u", null))).isFalse();
        assertThat(ReachableGate.reachable(new SmsRecipient("u", "+15550100"))).isTrue();
        assertThat(ReachableGate.reachable(new WhatsAppRecipient("u", "", null, null, null, null, null))).isFalse();
        assertThat(ReachableGate.reachable(PushRecipient.forUser("u-1"))).isTrue();
        assertThat(ReachableGate.reachable(new PushRecipient(null, null, null, null, "t", "b", null, null, null,
                null, null, null, List.of(" ")))).isFalse();
        assertThat(ReachableGate.reachable(new PushRecipient(null, null, "news", null, "t", "b", null, null, null,
                null, null))).isTrue();
        assertThat(ReachableGate.reachable(new EmailRecipient("u", "sam@example.com", null, null, null, null)))
                .isTrue();
    }

    @Test
    void gateIds_mustBeUnique_notBlank_andNotBuiltIn() {
        ChannelGate a = gate("org-policy", GateKind.POLICY, false, true);
        ChannelGate b = gate("org-policy", GateKind.PREFERENCE, false, true);

        assertThatThrownBy(() -> pipeline(Map.of(), Map.of(), List.of(a, b)))
                .hasMessageContaining("Two ChannelGate beans with id 'org-policy'");
        assertThatThrownBy(() -> pipeline(Map.of(), Map.of(), List.of(gate(" ", GateKind.POLICY, false, true))))
                .hasMessageContaining("has a blank id");
        assertThatThrownBy(() -> pipeline(Map.of(), Map.of(),
                List.of(gate(GatePipeline.REACHABLE, GateKind.POLICY, false, true))))
                .hasMessageContaining("uses the id 'reachable' of a built-in gate");
        assertThatThrownBy(() -> pipeline(Map.of(), Map.of(), List.of(gate("no-kind", null, false, true))))
                .hasMessageContaining("returned no kind");
    }

    @Test
    void gateSeesTheRuleAttributes() {
        List<Object> seen = new ArrayList<>();
        ChannelGate orgToggle = new ChannelGate() {
            @Override
            public String id() {
                return "org-toggle";
            }

            @Override
            public GateKind kind() {
                return GateKind.POLICY;
            }

            @Override
            public GateResult evaluate(GateContext context) {
                seen.add(context.attributes().get("org-toggleable"));
                return GateResult.allow();
            }
        };

        pipeline(Map.of(), Map.of(), List.of(orgToggle))
                .evaluate(context(false, List.of("org-toggle"), emailOf("u-1", "sam@example.com")));

        assertThat(seen).containsExactly(true);
    }
}
