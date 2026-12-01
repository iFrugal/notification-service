package com.lazydevs.notification.routing;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.model.EmailRecipient;
import com.lazydevs.notification.api.model.PushRecipient;
import com.lazydevs.notification.api.routing.ChannelRule;
import com.lazydevs.notification.api.routing.NotificationEvent;
import com.lazydevs.notification.api.routing.ResolvedRecipient;
import com.lazydevs.notification.api.routing.RoutingMode;
import com.lazydevs.notification.api.routing.RoutingRule;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Shared e-commerce fixtures for the routing tests. */
public final class RoutingFixtures {

    public static final Instant T0 = Instant.parse("2026-01-15T10:00:00Z");

    private RoutingFixtures() {
    }

    public static NotificationEvent orderShipped(String id) {
        return new NotificationEvent(id, "ORDER_SHIPPED", "shop-1", "order-42", T0,
                Map.of("orderId", "order-42", "carrier", "ACME Freight"));
    }

    public static RoutingRule rule(String eventType, RoutingMode mode, boolean mandatory, Duration maxAge,
                                   Map<Channel, ChannelRule> channels) {
        return new RoutingRule(eventType, mode, mandatory, maxAge, Map.of(), channels);
    }

    public static RoutingRule emailAndPush(String eventType, List<String> emailGates) {
        Map<Channel, ChannelRule> channels = new LinkedHashMap<>();
        channels.put(Channel.EMAIL, new ChannelRule("order-shipped", emailGates, Map.of()));
        channels.put(Channel.PUSH, ChannelRule.of("order-shipped"));
        return rule(eventType, RoutingMode.LIVE, false, null, channels);
    }

    public static ResolvedRecipient emailOf(String key, String address) {
        return new ResolvedRecipient(key, new EmailRecipient(key, address, null, null, null, null), "en-GB",
                Map.of("firstName", "Sam"));
    }

    public static ResolvedRecipient pushOf(String key) {
        return ResolvedRecipient.of(key, PushRecipient.forUser(key));
    }

    /** A clock the test moves by hand. */
    public static final class MutableClock extends Clock {

        private Instant now;

        public MutableClock(Instant start) {
            this.now = start;
        }

        public void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
