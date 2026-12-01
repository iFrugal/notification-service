package com.lazydevs.notification.routing;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.routing.DispatchStatus;

/**
 * Counters of the router and the dispatcher (DD-41, DD-43). The Micrometer
 * implementation is registered when the host has a {@code MeterRegistry};
 * otherwise {@link #NOOP} is used.
 */
public interface RoutingMetrics {

    /** Records nothing. */
    RoutingMetrics NOOP = new RoutingMetrics() {
    };

    /** Outcome tag of {@link #event}: no rule for the event type. */
    String EVENT_NO_RULE = "no_rule";
    /** Outcome tag of {@link #event}: the rule found no recipient. */
    String EVENT_NO_RECIPIENTS = "no_recipients";
    /** Outcome tag of {@link #event}: decisions recorded. */
    String EVENT_ROUTED = "routed";
    /** Outcome tag of {@link #event}: every decision was recorded before (a redelivery). */
    String EVENT_DUPLICATE = "duplicate";
    /** Outcome tag of {@link #event}: routing failed and the source will retry. */
    String EVENT_FAILED = "failed";

    /** {@code notification.routing.events{outcome}}: one per handled event. */
    default void event(String outcome) {
    }

    /**
     * {@code notification.routing.decisions{channel,status,gate}}: one per newly
     * recorded decision; {@code gate} is the denying gate, {@code none} otherwise.
     */
    default void decision(Channel channel, DispatchStatus status, String gate) {
    }

    /** {@code notification.dispatch{channel,outcome}}: one per dispatch attempt outcome. */
    default void dispatch(Channel channel, String outcome) {
    }
}
