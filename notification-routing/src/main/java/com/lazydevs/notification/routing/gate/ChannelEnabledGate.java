package com.lazydevs.notification.routing.gate;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.routing.ChannelGate;
import com.lazydevs.notification.api.routing.GateContext;
import com.lazydevs.notification.api.routing.GateKind;
import com.lazydevs.notification.api.routing.GateResult;

import java.util.EnumMap;
import java.util.Map;

/**
 * Built-in gate {@value GatePipeline#CHANNEL_ENABLED}: denies every dispatch on
 * a channel switched off by {@code notification.routing.channels.<channel>.enabled=false}.
 * Channels are on unless configured off.
 */
public final class ChannelEnabledGate implements ChannelGate {

    private final Map<Channel, Boolean> enabled;

    public ChannelEnabledGate(Map<Channel, Boolean> enabled) {
        this.enabled = enabled == null || enabled.isEmpty() ? Map.of() : new EnumMap<>(enabled);
    }

    @Override
    public String id() {
        return GatePipeline.CHANNEL_ENABLED;
    }

    @Override
    public GateKind kind() {
        return GateKind.POLICY;
    }

    @Override
    public GateResult evaluate(GateContext context) {
        return Boolean.FALSE.equals(enabled.get(context.channel()))
                ? GateResult.deny("channel disabled") : GateResult.allow();
    }
}
