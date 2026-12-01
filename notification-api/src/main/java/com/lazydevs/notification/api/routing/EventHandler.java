package com.lazydevs.notification.api.routing;

import java.util.Optional;
import java.util.Set;

/**
 * Receives events from an {@link EventSource} (DD-41). The router is the
 * library's handler.
 *
 * <p>Delivery is at least once, so a handler must be idempotent: the same
 * event (same {@link NotificationEvent#id()}) may arrive again after a crash,
 * a lost lease or a failed acknowledgement.
 *
 * @since 1.5.0
 */
@FunctionalInterface
public interface EventHandler {

    /**
     * Handle one event. Returning normally lets the source mark the event
     * processed; throwing makes the source retry it later, with backoff,
     * while it goes on with other events.
     *
     * @throws Exception when the event could not be handled and should be retried
     */
    @SuppressWarnings("java:S112") // the source retries on any failure, whatever its type
    void handle(NotificationEvent event) throws Exception;

    /**
     * The event types this handler acts on, so a source can skip the others
     * without calling it. Skipped events count as processed.
     *
     * @return the types, or empty for every type (the default)
     */
    default Optional<Set<String>> eventTypes() {
        return Optional.empty();
    }
}
