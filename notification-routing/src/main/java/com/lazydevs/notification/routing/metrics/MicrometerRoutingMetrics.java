package com.lazydevs.notification.routing.metrics;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.routing.DispatchStatus;
import com.lazydevs.notification.routing.RoutingMetrics;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.Locale;
import java.util.Objects;

/**
 * {@link RoutingMetrics} on Micrometer. Tags are bounded: channel, status,
 * outcome and gate id; never tenant, event id or recipient.
 */
public class MicrometerRoutingMetrics implements RoutingMetrics {

    /** Counter of handled events, tag {@code outcome}. */
    public static final String EVENTS = "notification.routing.events";
    /** Counter of recorded decisions, tags {@code channel}, {@code status}, {@code gate}. */
    public static final String DECISIONS = "notification.routing.decisions";
    /** Counter of dispatch outcomes, tags {@code channel}, {@code outcome}. */
    public static final String DISPATCH = "notification.dispatch";

    private final MeterRegistry registry;

    public MicrometerRoutingMetrics(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    @Override
    public void event(String outcome) {
        registry.counter(EVENTS, "outcome", outcome).increment();
    }

    @Override
    public void decision(Channel channel, DispatchStatus status, String gate) {
        registry.counter(DECISIONS, "channel", lower(channel), "status", status.name().toLowerCase(Locale.ROOT),
                "gate", gate == null ? "none" : gate).increment();
    }

    @Override
    public void dispatch(Channel channel, String outcome) {
        registry.counter(DISPATCH, "channel", lower(channel), "outcome", outcome).increment();
    }

    private static String lower(Channel channel) {
        return channel == null ? "unknown" : channel.name().toLowerCase(Locale.ROOT);
    }
}
