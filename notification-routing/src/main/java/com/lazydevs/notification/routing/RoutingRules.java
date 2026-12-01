package com.lazydevs.notification.routing;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.routing.ChannelRule;
import com.lazydevs.notification.api.routing.RoutingRule;
import com.lazydevs.notification.api.routing.RoutingRuleSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The validated routing rules of every {@link RoutingRuleSource}, by event
 * type (DD-41).
 *
 * <p>Validation fails startup with every problem found, not just the first:
 * a blank event type, an event type with two rules, a rule without channels,
 * a channel without a template, a blank or unknown gate id, a negative or
 * zero {@code maxAge}.
 */
public final class RoutingRules {

    private final Map<String, RoutingRule> byEventType;

    private RoutingRules(Map<String, RoutingRule> byEventType) {
        this.byEventType = Collections.unmodifiableMap(byEventType);
    }

    /**
     * Collect and validate the rules of {@code sources}.
     *
     * @param sources      the rule sources, in order
     * @param knownGateIds ids of every gate a rule may name
     * @throws IllegalStateException listing every problem when a rule is invalid
     */
    public static RoutingRules of(Collection<? extends RoutingRuleSource> sources, Set<String> knownGateIds) {
        List<RoutingRule> rules = new ArrayList<>();
        for (RoutingRuleSource source : sources) {
            List<RoutingRule> supplied = source.rules();
            if (supplied != null) {
                rules.addAll(supplied);
            }
        }
        return ofRules(rules, knownGateIds);
    }

    /** Validate {@code rules}; see {@link #of(Collection, Set)}. */
    public static RoutingRules ofRules(List<RoutingRule> rules, Set<String> knownGateIds) {
        List<String> problems = new ArrayList<>();
        Map<String, RoutingRule> byType = new LinkedHashMap<>();
        for (int i = 0; i < rules.size(); i++) {
            RoutingRule rule = rules.get(i);
            if (rule == null) {
                problems.add("rule #" + i + " is null");
                continue;
            }
            String where = rule.eventType() == null || rule.eventType().isBlank()
                    ? "rule #" + i : "rule " + rule.eventType();
            if (rule.eventType() == null || rule.eventType().isBlank()) {
                problems.add(where + ": event-type must not be blank");
            } else if (byType.putIfAbsent(rule.eventType(), rule) != null) {
                problems.add(where + ": the event type has more than one rule");
            }
            Duration maxAge = rule.maxAge();
            if (maxAge != null && (maxAge.isZero() || maxAge.isNegative())) {
                problems.add(where + ": max-age must be positive, got " + maxAge);
            }
            if (rule.channels().isEmpty()) {
                problems.add(where + ": no channels");
            }
            for (Map.Entry<Channel, ChannelRule> entry : rule.channels().entrySet()) {
                validateChannel(where, entry.getKey(), entry.getValue(), knownGateIds, problems);
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Invalid notification routing rules:\n  - "
                    + String.join("\n  - ", problems));
        }
        return new RoutingRules(byType);
    }

    private static void validateChannel(String where, Channel channel, ChannelRule channelRule,
                                        Set<String> knownGateIds, List<String> problems) {
        if (channel == null) {
            problems.add(where + ": a channel is null");
            return;
        }
        String at = where + ", channel " + channel.name().toLowerCase(java.util.Locale.ROOT);
        if (channelRule == null) {
            problems.add(at + ": no settings");
            return;
        }
        if (channelRule.templateId() == null || channelRule.templateId().isBlank()) {
            problems.add(at + ": template-id must not be blank");
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String gate : channelRule.gates()) {
            if (gate == null || gate.isBlank()) {
                problems.add(at + ": a gate id is blank");
            } else if (!knownGateIds.contains(gate)) {
                problems.add(at + ": unknown gate '" + gate + "' (known gates: " + knownGateIds + ")");
            } else if (!seen.add(gate)) {
                problems.add(at + ": gate '" + gate + "' is named twice");
            }
        }
    }

    /** The rule of {@code eventType}, if any. */
    public Optional<RoutingRule> find(String eventType) {
        return eventType == null ? Optional.empty() : Optional.ofNullable(byEventType.get(eventType));
    }

    /** Every event type with a rule. */
    public Set<String> eventTypes() {
        return byEventType.keySet();
    }

    /** Every rule, in source order. */
    public Collection<RoutingRule> all() {
        return byEventType.values();
    }
}
