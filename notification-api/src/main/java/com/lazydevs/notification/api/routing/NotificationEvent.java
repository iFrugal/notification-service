package com.lazydevs.notification.api.routing;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * A domain event that may cause notifications (DD-41), for example
 * {@code ORDER_SHIPPED}. Events come from an {@link EventSource}; the router
 * turns each one into dispatch decisions.
 *
 * @param id         globally unique and stable across redelivery: a redelivered
 *                   event carries the same id, which is what makes routing
 *                   idempotent. Never blank.
 * @param type       event type, the key of a routing rule. Never blank.
 * @param tenantId   tenant the event belongs to, {@code null} for none
 * @param key        key of the entity the event is about (an order id), or {@code null}
 * @param occurredAt when the event happened; a rule's {@code maxAge} counts from it.
 *                   Never {@code null}.
 * @param payload    the facts of the event, immutable, never {@code null}; it is the
 *                   base of every template model built for the event
 * @since 1.5.0
 */
public record NotificationEvent(
        String id,
        String type,
        String tenantId,
        String key,
        Instant occurredAt,
        Map<String, Object> payload) {

    public NotificationEvent {
        RoutingValues.requireText(id, "event id");
        RoutingValues.requireText(type, "event type");
        Objects.requireNonNull(occurredAt, "occurredAt");
        payload = RoutingValues.copy(payload);
    }

    /** An event without tenant or entity key. */
    public static NotificationEvent of(String id, String type, Instant occurredAt, Map<String, Object> payload) {
        return new NotificationEvent(id, type, null, null, occurredAt, payload);
    }
}
