package com.lazydevs.notification.routing.gate;

import com.lazydevs.notification.api.routing.ChannelGate;
import com.lazydevs.notification.api.routing.GateContext;
import com.lazydevs.notification.api.routing.GateKind;
import com.lazydevs.notification.api.routing.GateResult;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Runs the gates of one dispatch in the fixed order of DD-41:
 * <ol>
 *   <li>{@value #CHANNEL_ENABLED}, then {@value #EVENT_ENABLED} (configuration),</li>
 *   <li>the global gates, in the order given (Spring {@code @Order}),</li>
 *   <li>the gates the channel rule names, in the rule's order (a named gate that
 *       is also global already ran and is not run again),</li>
 *   <li>{@value #REACHABLE}.</li>
 * </ol>
 * For a rule marked {@code mandatory}, gates of kind {@link GateKind#PREFERENCE}
 * are skipped; {@link GateKind#POLICY} gates always run. The first deny wins.
 * A gate that throws propagates, failing the event so its source retries it.
 */
public final class GatePipeline {

    /** Id of the built-in channel switch gate. */
    public static final String CHANNEL_ENABLED = "channel-enabled";
    /** Id of the built-in event switch gate. */
    public static final String EVENT_ENABLED = "event-enabled";
    /** Id of the built-in address gate. */
    public static final String REACHABLE = "reachable";

    private static final Set<String> BUILT_IN = Set.of(CHANNEL_ENABLED, EVENT_ENABLED, REACHABLE);

    private final List<ChannelGate> head;
    private final Map<String, ChannelGate> byId;
    private final ChannelGate reachable;

    /**
     * @param channelEnabled the built-in channel switch
     * @param eventEnabled   the built-in event switch
     * @param gates          the application's gates, global ones in the order they run
     * @param reachable      the built-in address check
     * @throws IllegalStateException when a gate has a blank, duplicate or built-in id, or no kind
     */
    public GatePipeline(ChannelGate channelEnabled, ChannelGate eventEnabled, List<? extends ChannelGate> gates,
                        ChannelGate reachable) {
        Map<String, ChannelGate> custom = new LinkedHashMap<>();
        List<ChannelGate> ordered = new ArrayList<>();
        ordered.add(Objects.requireNonNull(channelEnabled, "channelEnabled"));
        ordered.add(Objects.requireNonNull(eventEnabled, "eventEnabled"));
        for (ChannelGate gate : gates == null ? List.<ChannelGate>of() : gates) {
            String id = gate.id();
            if (id == null || id.isBlank()) {
                throw new IllegalStateException("ChannelGate " + gate.getClass().getName() + " has a blank id");
            }
            if (BUILT_IN.contains(id)) {
                throw new IllegalStateException("ChannelGate " + gate.getClass().getName() + " uses the id '" + id
                        + "' of a built-in gate; choose another id");
            }
            if (gate.kind() == null) {
                throw new IllegalStateException("ChannelGate '" + id + "' returned no kind");
            }
            ChannelGate existing = custom.putIfAbsent(id, gate);
            if (existing != null) {
                throw new IllegalStateException("Two ChannelGate beans with id '" + id + "': "
                        + existing.getClass().getName() + " and " + gate.getClass().getName());
            }
            if (gate.global()) {
                ordered.add(gate);
            }
        }
        this.head = List.copyOf(ordered);
        this.byId = Collections.unmodifiableMap(custom);
        this.reachable = Objects.requireNonNull(reachable, "reachable");
    }

    /** Ids a channel rule may name under {@code gates}: the application's gates. */
    public Set<String> nameableGateIds() {
        return byId.keySet();
    }

    /** Run the gates for one dispatch. */
    public GateDecision evaluate(GateContext context) {
        boolean mandatory = context.rule().mandatory();
        for (ChannelGate gate : head) {
            GateDecision decision = check(gate, context, mandatory);
            if (decision != null) {
                return decision;
            }
        }
        for (String id : context.channelRule().gates()) {
            ChannelGate gate = byId.get(id);
            if (gate == null) {
                // Rules are validated against the gates at startup; a rule built by hand may not be.
                throw new IllegalStateException("Unknown gate '" + id + "' in the rule of " + context.event().type());
            }
            if (gate.global()) {
                continue;
            }
            GateDecision decision = check(gate, context, mandatory);
            if (decision != null) {
                return decision;
            }
        }
        GateDecision decision = check(reachable, context, mandatory);
        return decision != null ? decision : GateDecision.allow();
    }

    /** {@code null} when the gate allowed the dispatch or did not apply. */
    private static GateDecision check(ChannelGate gate, GateContext context, boolean mandatory) {
        if (mandatory && gate.kind() == GateKind.PREFERENCE) {
            return null;
        }
        GateResult result = gate.evaluate(context);
        if (result == null) {
            throw new IllegalStateException("ChannelGate '" + gate.id() + "' returned no result");
        }
        return result.allowed() ? null : GateDecision.deny(gate.id(), result.reason());
    }
}
