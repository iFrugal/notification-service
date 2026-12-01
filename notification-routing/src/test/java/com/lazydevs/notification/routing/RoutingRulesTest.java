package com.lazydevs.notification.routing;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.routing.ChannelRule;
import com.lazydevs.notification.api.routing.RoutingMode;
import com.lazydevs.notification.api.routing.RoutingRule;
import com.lazydevs.notification.api.routing.RoutingRuleSource;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.lazydevs.notification.routing.RoutingFixtures.emailAndPush;
import static com.lazydevs.notification.routing.RoutingFixtures.rule;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RoutingRulesTest {

    @Test
    void validRules_fromSeveralSources_areFoundByEventType() {
        RoutingRuleSource shipping = () -> List.of(emailAndPush("ORDER_SHIPPED", List.of("quiet-hours")));
        RoutingRuleSource billing = () -> List.of(emailAndPush("PAYMENT_FAILED", List.of()));

        RoutingRules rules = RoutingRules.of(List.of(shipping, billing), Set.of("quiet-hours"));

        assertThat(rules.eventTypes()).containsExactly("ORDER_SHIPPED", "PAYMENT_FAILED");
        assertThat(rules.find("ORDER_SHIPPED")).get().extracting(RoutingRule::mode).isEqualTo(RoutingMode.LIVE);
        assertThat(rules.find("ORDER_CANCELLED")).isEmpty();
        assertThat(rules.find(null)).isEmpty();
    }

    @Test
    void everyProblemIsReported_inOneStartupFailure() {
        Map<Channel, ChannelRule> blankTemplate = new LinkedHashMap<>();
        blankTemplate.put(Channel.EMAIL, new ChannelRule(" ", List.of("missing-gate", ""), Map.of()));
        Map<Channel, ChannelRule> twiceNamed = Map.of(Channel.SMS,
                new ChannelRule("t", List.of("quiet-hours", "quiet-hours"), Map.of()));
        List<RoutingRule> rules = List.of(
                emailAndPush("ORDER_SHIPPED", List.of()),
                emailAndPush("ORDER_SHIPPED", List.of()),
                rule(" ", RoutingMode.LIVE, false, null, Map.of(Channel.EMAIL, ChannelRule.of("t"))),
                rule("NO_CHANNELS", RoutingMode.LIVE, false, null, Map.of()),
                rule("BAD_TEMPLATE", RoutingMode.LIVE, false, null, blankTemplate),
                rule("TWICE", RoutingMode.LIVE, false, null, twiceNamed),
                rule("OLD", RoutingMode.SHADOW, false, Duration.ZERO, Map.of(Channel.EMAIL, ChannelRule.of("t"))));

        assertThatThrownBy(() -> RoutingRules.ofRules(rules, Set.of("quiet-hours")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rule ORDER_SHIPPED: the event type has more than one rule")
                .hasMessageContaining("rule #2: event-type must not be blank")
                .hasMessageContaining("rule NO_CHANNELS: no channels")
                .hasMessageContaining("rule BAD_TEMPLATE, channel email: template-id must not be blank")
                .hasMessageContaining("rule BAD_TEMPLATE, channel email: unknown gate 'missing-gate'")
                .hasMessageContaining("rule BAD_TEMPLATE, channel email: a gate id is blank")
                .hasMessageContaining("rule TWICE, channel sms: gate 'quiet-hours' is named twice")
                .hasMessageContaining("rule OLD: max-age must be positive");
    }

    @Test
    void unknownGate_listsTheKnownOnes() {
        List<RoutingRule> rules = List.of(emailAndPush("ORDER_SHIPPED", List.of("quiet-hour")));

        assertThatThrownBy(() -> RoutingRules.ofRules(rules, Set.of("quiet-hours")))
                .hasMessageContaining("unknown gate 'quiet-hour' (known gates: [quiet-hours])");
    }

    @Test
    void ruleDefaults_liveMode_andImmutableMaps() {
        RoutingRule rule = new RoutingRule("ORDER_SHIPPED", null, false, null, null,
                Map.of(Channel.EMAIL, ChannelRule.of("t")));

        assertThat(rule.mode()).isEqualTo(RoutingMode.LIVE);
        assertThat(rule.attributes()).isEmpty();
        assertThat(ChannelRule.of("t").gates()).isEmpty();
    }
}
