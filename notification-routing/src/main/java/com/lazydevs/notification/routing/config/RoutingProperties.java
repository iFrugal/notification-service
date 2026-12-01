package com.lazydevs.notification.routing.config;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.routing.RoutingMode;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Event routing and durable dispatch (DD-41, DD-43), bound under
 * {@code notification.routing.*}. Nothing here is read unless
 * {@code notification.routing.enabled=true}.
 *
 * <pre>
 * notification:
 *   routing:
 *     enabled: true
 *     rules:
 *       - event-type: ORDER_SHIPPED
 *         max-age: PT24H
 *         channels:
 *           email:
 *             template-id: order-shipped
 *           push:
 *             template-id: order-shipped
 *             gates: [quiet-hours]
 *     channels:
 *       sms:
 *         enabled: false
 *     events:
 *       "[PAYMENT_FAILED]":
 *         enabled: false
 * </pre>
 */
@Data
@ConfigurationProperties(prefix = "notification.routing")
public class RoutingProperties {

    /** Route events to channels and dispatch them. Off by default; nothing of this module runs while off. */
    private boolean enabled = false;

    /** Routing rules, one per event type. */
    private List<Rule> rules = new ArrayList<>();

    /** Per-channel switches and attempt limits. */
    private Map<Channel, ChannelSettings> channels = new LinkedHashMap<>();

    /**
     * Per-event-type switches. Write keys in brackets ({@code "[ORDER_SHIPPED]"}) to keep
     * them exact; unbracketed keys lose characters such as {@code _}, which the event gate
     * tolerates by ignoring case and every character other than letters and digits.
     */
    private Map<String, EventSettings> events = new LinkedHashMap<>();

    /** The dispatcher. */
    private Dispatch dispatch = new Dispatch();

    /** One routing rule. */
    @Data
    public static class Rule {

        /** The event type the rule routes. */
        private String eventType;

        /** {@code live} sends; {@code shadow} records decisions and sends nothing. */
        private RoutingMode mode = RoutingMode.LIVE;

        /** A message recipients cannot opt out of: PREFERENCE gates do not run. */
        private boolean mandatory = false;

        /** How long after the event a dispatch may still be sent; unset for no limit. */
        private Duration maxAge;

        /** Free-form values for the application's gates; the library does not read them. */
        private Map<String, Object> attributes = new LinkedHashMap<>();

        /** The channels, in routing order, with their template and gates. */
        private Map<Channel, ChannelRuleSettings> channels = new LinkedHashMap<>();
    }

    /** One channel of a rule. */
    @Data
    public static class ChannelRuleSettings {

        /** Template id rendered for the channel. */
        private String templateId;

        /** Ids of the application's gates that run for this channel, in order. */
        private List<String> gates = new ArrayList<>();

        /** Free-form values for the application's gates; the library does not read them. */
        private Map<String, Object> attributes = new LinkedHashMap<>();
    }

    /** Switch and attempts of one channel. */
    @Data
    public static class ChannelSettings {

        /** When false, every dispatch on the channel is skipped by the channel-enabled gate. */
        private boolean enabled = true;

        /** Most send attempts of a dispatch on the channel before it is dead. */
        private int maxAttempts = 5;
    }

    /** Switch of one event type. */
    @Data
    public static class EventSettings {

        /** When false, every dispatch of the event type is skipped by the event-enabled gate. */
        private boolean enabled = true;
    }

    /** The dispatcher. */
    @Data
    public static class Dispatch {

        /** Run the dispatcher in this application. Turn off in a replica that should only route. */
        private boolean enabled = true;

        /** Delay between polls for due dispatches. */
        private Duration interval = Duration.ofSeconds(1);

        /** Most dispatches claimed per poll. */
        private int batchSize = 50;

        /** How long a claimed dispatch stays with this replica; longer than any send takes. */
        private Duration lease = Duration.ofMinutes(5);

        /** This replica's name on its leases. Blank: host name plus a random suffix. */
        private String owner;

        /** Caller id of the dispatcher's sends, part of their idempotency scope. */
        private String callerId = "notification-routing";

        /** Delay after the first failed attempt. */
        private Duration initialDelay = Duration.ofSeconds(10);

        /** Growth of the delay per attempt. */
        private double multiplier = 2.0;

        /** Longest computed delay between attempts. */
        private Duration maxDelay = Duration.ofHours(1);

        /** Random spread of the delay, as a fraction of it. */
        private double jitter = 0.2;

        /** Longest Retry-After hint honoured; a longer one is cut to this. */
        private Duration maxRetryAfter = Duration.ofHours(24);

        /**
         * How long a finished dispatch (sent, dead, skipped, shadow, expired) is kept
         * after its last change before the JDBC store's purge deletes it.
         */
        private Duration retention = Duration.ofDays(30);

        /** Most records the in-memory store keeps; the oldest finished ones go first. */
        private int maxEntries = 10_000;
    }
}
