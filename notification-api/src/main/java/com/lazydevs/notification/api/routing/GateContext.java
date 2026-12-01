package com.lazydevs.notification.api.routing;

import com.lazydevs.notification.api.Channel;

import java.util.Map;
import java.util.Objects;

/**
 * What a {@link ChannelGate} decides on: one event, one channel, one recipient.
 *
 * @param event       the event
 * @param rule        the event's routing rule
 * @param channel     the channel
 * @param channelRule the rule's entry for the channel
 * @param recipient   the recipient
 * @since 1.5.0
 */
public record GateContext(
        NotificationEvent event,
        RoutingRule rule,
        Channel channel,
        ChannelRule channelRule,
        ResolvedRecipient recipient) {

    public GateContext {
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(rule, "rule");
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(channelRule, "channelRule");
        Objects.requireNonNull(recipient, "recipient");
    }

    /**
     * The rule's free-form attributes, for host-specific flags such as "this
     * event can be switched off by an organisation". The library never reads
     * them.
     */
    public Map<String, Object> attributes() {
        return rule.attributes();
    }
}
