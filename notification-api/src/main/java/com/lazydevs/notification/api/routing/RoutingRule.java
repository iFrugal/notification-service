package com.lazydevs.notification.api.routing;

import com.lazydevs.notification.api.Channel;

import java.time.Duration;
import java.util.Map;

/**
 * Which channels an event type goes to, with which template and gates (DD-41).
 *
 * @param eventType  the event type; not blank once validated
 * @param mode       {@link RoutingMode#LIVE} (the default for {@code null}) or
 *                   {@link RoutingMode#SHADOW}
 * @param mandatory  {@code true} for messages a recipient cannot opt out of:
 *                   {@link GateKind#PREFERENCE} gates do not run
 * @param maxAge     how long after the event's {@code occurredAt} a dispatch may
 *                   still be sent; later it expires unsent. {@code null} for no limit.
 * @param attributes free-form, host-specific values that gates may read; never {@code null}
 * @param channels   the channels in the order they are routed; never {@code null}
 * @since 1.5.0
 */
public record RoutingRule(
        String eventType,
        RoutingMode mode,
        boolean mandatory,
        Duration maxAge,
        Map<String, Object> attributes,
        Map<Channel, ChannelRule> channels) {

    public RoutingRule {
        mode = mode == null ? RoutingMode.LIVE : mode;
        attributes = RoutingValues.copy(attributes);
        channels = RoutingValues.copy(channels);
    }
}
