package com.lazydevs.notification.api.routing;

import java.util.List;
import java.util.Map;

/**
 * One channel of a {@link RoutingRule}.
 *
 * @param templateId template the dispatch renders; not blank once validated
 * @param gates      ids of the {@link ChannelGate}s that run for this channel,
 *                   in order, after the global gates; never {@code null}
 * @param attributes free-form, host-specific values; never {@code null}
 * @since 1.5.0
 */
public record ChannelRule(String templateId, List<String> gates, Map<String, Object> attributes) {

    public ChannelRule {
        gates = RoutingValues.copy(gates);
        attributes = RoutingValues.copy(attributes);
    }

    /** A channel rule with a template and nothing else. */
    public static ChannelRule of(String templateId) {
        return new ChannelRule(templateId, List.of(), Map.of());
    }
}
