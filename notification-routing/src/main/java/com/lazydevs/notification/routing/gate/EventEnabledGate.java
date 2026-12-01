package com.lazydevs.notification.routing.gate;

import com.lazydevs.notification.api.routing.ChannelGate;
import com.lazydevs.notification.api.routing.GateContext;
import com.lazydevs.notification.api.routing.GateKind;
import com.lazydevs.notification.api.routing.GateResult;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Built-in gate {@value GatePipeline#EVENT_ENABLED}: denies every dispatch of
 * an event type switched off by {@code notification.routing.events.<type>.enabled=false}.
 * Event types are on unless configured off.
 *
 * <p>Event types are matched ignoring case and every character other than a
 * letter or a digit, because Spring Boot drops characters such as {@code _}
 * from map keys that are not written in brackets: {@code ORDER_SHIPPED} in
 * YAML binds as {@code ORDERSHIPPED}, and still matches the event type
 * {@code ORDER_SHIPPED}.
 */
public final class EventEnabledGate implements ChannelGate {

    private final Map<String, Boolean> enabled;

    public EventEnabledGate(Map<String, Boolean> enabledByEventType) {
        Map<String, Boolean> byCanonical = new HashMap<>();
        if (enabledByEventType != null) {
            enabledByEventType.forEach((type, on) -> {
                if (type != null && on != null) {
                    byCanonical.put(canonical(type), on);
                }
            });
        }
        this.enabled = Map.copyOf(byCanonical);
    }

    /** The form event types are compared in: letters and digits only, lower case. */
    public static String canonical(String eventType) {
        StringBuilder out = new StringBuilder(eventType.length());
        for (int i = 0; i < eventType.length(); i++) {
            char c = eventType.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                out.append(c);
            }
        }
        return out.toString().toLowerCase(Locale.ROOT);
    }

    /** Whether {@code eventType} is switched on. */
    public boolean isEnabled(String eventType) {
        return !Boolean.FALSE.equals(enabled.get(canonical(eventType)));
    }

    @Override
    public String id() {
        return GatePipeline.EVENT_ENABLED;
    }

    @Override
    public GateKind kind() {
        return GateKind.POLICY;
    }

    @Override
    public GateResult evaluate(GateContext context) {
        return isEnabled(context.event().type()) ? GateResult.allow() : GateResult.deny("event disabled");
    }
}
