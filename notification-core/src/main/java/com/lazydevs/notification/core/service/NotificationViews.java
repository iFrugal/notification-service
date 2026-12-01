package com.lazydevs.notification.core.service;

import com.lazydevs.notification.api.delivery.DeliveryEvent;
import com.lazydevs.notification.api.delivery.DeliveryEventStore;
import com.lazydevs.notification.api.delivery.DeliveryStatus;
import com.lazydevs.notification.api.model.NotificationAudit;
import com.lazydevs.notification.api.model.NotificationView;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Builds a {@link NotificationView} from an audit record and the delivery
 * events of its provider message id (DD-33, the DD-18 join): the reported
 * delivery status by the precedence of {@link #latest(List)}, and the first
 * time each of {@code SENT}, {@code DELIVERED} and {@code READ} was reached
 * (DD-39).
 */
@Slf4j
final class NotificationViews {

    /** Tier of {@code DELIVERED}; {@code READ} is the only tier above it. */
    static final int TIER_DELIVERED = 3;

    /** The order {@link #latest(List)} documents; the maximum wins. */
    private static final Comparator<DeliveryEvent> PRECEDENCE = Comparator
            .comparingInt((DeliveryEvent event) -> tier(event.status()))
            .thenComparing(DeliveryEvent::timestamp)
            .thenComparingInt(event -> rankInTier(event.status()))
            .thenComparing(DeliveryEvent::providerEventId, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(DeliveryEvent::reason, Comparator.nullsFirst(Comparator.naturalOrder()));

    private final DeliveryEventStore deliveryEvents;

    /**
     * @param deliveryEvents the delivery event store, or {@code null} when
     *                       delivery events are not kept
     */
    NotificationViews(DeliveryEventStore deliveryEvents) {
        this.deliveryEvents = deliveryEvents;
    }

    NotificationView toView(NotificationAudit audit) {
        List<DeliveryEvent> events = deliveryEventsOf(audit);
        DeliveryEvent latest = latest(events).orElse(null);
        Instant deliveredAt = audit.getDeliveredAt();
        if (deliveredAt == null && latest != null && tier(latest.status()) >= TIER_DELIVERED) {
            // READ implies DELIVERED: the first delivery when its callback came, else the first read
            deliveredAt = firstOf(events, DeliveryStatus.DELIVERED)
                    .orElseGet(() -> firstOf(events, DeliveryStatus.READ).orElse(null));
        }
        return new NotificationView(
                audit.getRequestId(),
                audit.getTenantId(),
                audit.getCallerId(),
                audit.getIdempotencyKey(),
                audit.getCorrelationId(),
                audit.getChannel(),
                audit.getNotificationType(),
                audit.getProvider(),
                audit.getTemplateId(),
                audit.getRecipientCount(),
                audit.getMetadata(),
                audit.getStatus(),
                audit.getFailureType(),
                audit.getErrorCode(),
                audit.getErrorMessage(),
                audit.getProviderMessageId(),
                audit.getReceivedAt(),
                audit.getSentAt(),
                deliveredAt,
                audit.getFailedAt(),
                audit.getUpdatedAt(),
                latest == null ? null : latest.status().name(),
                latest == null ? null : latest.timestamp(),
                firstOf(events, DeliveryStatus.SENT).orElse(null),
                firstOf(events, DeliveryStatus.READ).orElse(null));
    }

    /**
     * The delivery events of the audit record's provider message id. A failing
     * store is logged and treated as "no event", so the view still answers.
     */
    private List<DeliveryEvent> deliveryEventsOf(NotificationAudit audit) {
        if (deliveryEvents == null || isBlank(audit.getProvider()) || isBlank(audit.getProviderMessageId())) {
            return List.of();
        }
        try {
            return deliveryEvents.findByProviderMessageId(audit.getProvider(), audit.getProviderMessageId())
                    .orElse(List.of());
        } catch (RuntimeException e) {
            log.warn("Delivery event lookup failed for the status view: {}", e.toString());
            return List.of();
        }
    }

    /**
     * The event the view reports as the delivery status (DD-33, DD-39). The
     * choice depends only on the events, never on the order the store returns
     * them in. An event wins over another when, compared in this order, it has:
     * <ol>
     *   <li>the higher tier: {@code READ} 4, {@code DELIVERED} 3, a failure
     *       ({@code BOUNCED}, {@code FAILED_AT_PROVIDER}, {@code COMPLAINED}) 2,
     *       anything else ({@code SENT}, {@code UNKNOWN}, a status added later) 1.
     *       So a delivery never moves backwards: neither a failure nor a late
     *       {@code SENT} replaces {@code DELIVERED} or {@code READ}, while a
     *       failure replaces {@code SENT};</li>
     *   <li>the later timestamp;</li>
     *   <li>the higher rank within the tier: {@code BOUNCED} 3,
     *       {@code FAILED_AT_PROVIDER} 2, {@code COMPLAINED} 1; {@code SENT} 1,
     *       anything else 0;</li>
     *   <li>the greater provider event id, a missing id counting as the least;</li>
     *   <li>the greater reason, a missing reason counting as the least.</li>
     * </ol>
     * Events equal on all of these are interchangeable for the view.
     */
    static Optional<DeliveryEvent> latest(List<DeliveryEvent> events) {
        return events.stream().max(PRECEDENCE);
    }

    static int tier(DeliveryStatus status) {
        return switch (status) {
            case READ -> 4;
            case DELIVERED -> TIER_DELIVERED;
            case BOUNCED, FAILED_AT_PROVIDER, COMPLAINED -> 2;
            default -> 1;
        };
    }

    private static int rankInTier(DeliveryStatus status) {
        return switch (status) {
            case BOUNCED -> 3;
            case FAILED_AT_PROVIDER -> 2;
            case COMPLAINED, SENT -> 1;
            default -> 0;
        };
    }

    /** The earliest timestamp of an event with {@code status}. */
    private static Optional<Instant> firstOf(List<DeliveryEvent> events, DeliveryStatus status) {
        return events.stream()
                .filter(event -> event.status() == status)
                .map(DeliveryEvent::timestamp)
                .min(Comparator.naturalOrder());
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
