package com.lazydevs.notification.routing;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.routing.ChannelRule;
import com.lazydevs.notification.api.routing.DispatchRecord;
import com.lazydevs.notification.api.routing.DispatchStatus;
import com.lazydevs.notification.api.routing.DispatchStore;
import com.lazydevs.notification.api.routing.EventHandler;
import com.lazydevs.notification.api.routing.GateContext;
import com.lazydevs.notification.api.routing.NotificationEvent;
import com.lazydevs.notification.api.routing.RecipientResolver;
import com.lazydevs.notification.api.routing.ResolvedRecipient;
import com.lazydevs.notification.api.routing.RoutingMode;
import com.lazydevs.notification.api.routing.RoutingRule;
import com.lazydevs.notification.routing.gate.GateDecision;
import com.lazydevs.notification.routing.gate.GatePipeline;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Turns one event into recorded dispatch decisions (DD-41): for each channel
 * of the event's rule, the recipients from the {@link RecipientResolver}, the
 * gate pipeline per recipient, and one {@link DispatchRecord} per
 * {@code (event, channel, recipientKey)}, written with
 * {@link DispatchStore#recordAll}.
 *
 * <p>Idempotent: the store inserts a decision only when none exists for its
 * key, so handling a redelivered event, or an event whose acknowledgement was
 * lost after the write, changes nothing. A resolver, gate or store failure is
 * thrown, and the source retries the whole event.
 *
 * <p>Decisions: {@link DispatchStatus#SKIPPED} with {@code gate-id: reason}
 * when a gate denies, otherwise {@link DispatchStatus#SHADOW} for a rule in
 * shadow mode and {@link DispatchStatus#PENDING} for a live one. Within one
 * channel, a second recipient with the same key is ignored.
 */
@Slf4j
public class EventRouter implements EventHandler {

    private final RoutingRules rules;
    private final RecipientResolver resolver;
    private final GatePipeline gates;
    private final DispatchStore store;
    private final RoutingMetrics metrics;
    private final Supplier<String> ids;

    public EventRouter(RoutingRules rules, RecipientResolver resolver, GatePipeline gates, DispatchStore store,
                       RoutingMetrics metrics) {
        this(rules, resolver, gates, store, metrics, () -> UUID.randomUUID().toString());
    }

    /** @param ids supplies dispatch ids; a test seam */
    EventRouter(RoutingRules rules, RecipientResolver resolver, GatePipeline gates, DispatchStore store,
                RoutingMetrics metrics, Supplier<String> ids) {
        this.rules = Objects.requireNonNull(rules, "rules");
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.gates = Objects.requireNonNull(gates, "gates");
        this.store = Objects.requireNonNull(store, "store");
        this.metrics = metrics == null ? RoutingMetrics.NOOP : metrics;
        this.ids = Objects.requireNonNull(ids, "ids");
    }

    /** Event types that have a rule; a source may skip every other type. */
    public Set<String> routedEventTypes() {
        return rules.eventTypes();
    }

    @Override
    public Optional<Set<String>> eventTypes() {
        return Optional.of(routedEventTypes());
    }

    @Override
    public void handle(NotificationEvent event) {
        Objects.requireNonNull(event, "event");
        Optional<RoutingRule> found = rules.find(event.type());
        if (found.isEmpty()) {
            log.debug("No routing rule: eventId={}, type={}", LogValues.safe(event.id()), LogValues.safe(event.type()));
            metrics.event(RoutingMetrics.EVENT_NO_RULE);
            return;
        }
        RoutingRule rule = found.get();
        try (MDC.MDCCloseable _ = MDC.putCloseable("eventId", event.id());
             MDC.MDCCloseable _ = MDC.putCloseable("tenantId", event.tenantId())) {
            List<DispatchRecord> decisions = decide(event, rule);
            List<DispatchRecord> recorded = decisions.isEmpty() ? List.of() : store.recordAll(decisions);
            recorded.forEach(r -> metrics.decision(r.channel(), r.status(), gateOf(r)));
            String outcome = decisions.isEmpty() ? RoutingMetrics.EVENT_NO_RECIPIENTS
                    : recorded.isEmpty() ? RoutingMetrics.EVENT_DUPLICATE : RoutingMetrics.EVENT_ROUTED;
            metrics.event(outcome);
            log.info("Routed event: eventId={}, type={}, tenantId={}, mode={}, decisions={}, recorded={}",
                    LogValues.safe(event.id()), LogValues.safe(event.type()), LogValues.safe(event.tenantId()),
                    rule.mode(), decisions.size(), recorded.size());
        } catch (RuntimeException e) {
            metrics.event(RoutingMetrics.EVENT_FAILED);
            throw e;
        }
    }

    private List<DispatchRecord> decide(NotificationEvent event, RoutingRule rule) {
        Instant expiresAt = rule.maxAge() == null ? null : event.occurredAt().plus(rule.maxAge());
        List<DispatchRecord> decisions = new ArrayList<>();
        for (Map.Entry<Channel, ChannelRule> entry : rule.channels().entrySet()) {
            Channel channel = entry.getKey();
            ChannelRule channelRule = entry.getValue();
            List<ResolvedRecipient> recipients = resolver.resolve(event, channel);
            if (recipients == null) {
                continue;
            }
            Set<String> seen = new HashSet<>();
            for (ResolvedRecipient recipient : recipients) {
                check(recipient, channel, event);
                if (!seen.add(recipient.recipientKey())) {
                    continue;
                }
                GateDecision gate = gates.evaluate(new GateContext(event, rule, channel, channelRule, recipient));
                DispatchStatus status;
                if (!gate.allowed()) {
                    status = DispatchStatus.SKIPPED;
                } else {
                    status = rule.mode() == RoutingMode.SHADOW ? DispatchStatus.SHADOW : DispatchStatus.PENDING;
                }
                decisions.add(DispatchRecord.builder()
                        .id(ids.get())
                        .tenantId(event.tenantId())
                        .eventId(event.id())
                        .eventType(event.type())
                        .channel(channel)
                        .recipientKey(recipient.recipientKey())
                        .recipient(recipient.recipient())
                        .templateId(channelRule.templateId())
                        .model(model(event, recipient))
                        .locale(recipient.locale())
                        .status(status)
                        .skipReason(gate.skipReason())
                        .occurredAt(event.occurredAt())
                        .expiresAt(expiresAt)
                        .build());
            }
        }
        return decisions;
    }

    /** A resolver that returns a recipient of another channel has a bug; failing loudly beats sending wrongly. */
    private static void check(ResolvedRecipient recipient, Channel channel, NotificationEvent event) {
        if (recipient == null) {
            throw new IllegalStateException("RecipientResolver returned a null recipient for event "
                    + event.type() + " on " + channel);
        }
        if (!channel.name().equals(recipient.recipient().channelType())) {
            throw new IllegalStateException("RecipientResolver returned a " + recipient.recipient().channelType()
                    + " recipient for channel " + channel + " (event " + event.type() + ")");
        }
    }

    private static Map<String, Object> model(NotificationEvent event, ResolvedRecipient recipient) {
        Map<String, Object> model = new LinkedHashMap<>(event.payload());
        model.putAll(recipient.model());
        return model;
    }

    private static String gateOf(DispatchRecord record) {
        if (record.skipReason() == null) {
            return "none";
        }
        int colon = record.skipReason().indexOf(':');
        return colon < 0 ? record.skipReason() : record.skipReason().substring(0, colon);
    }
}
