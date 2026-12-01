package com.lazydevs.notification.api.routing;

/**
 * Where events come from (DD-41, DD-42): a host-owned outbox table, a Kafka
 * topic, or anything else that can deliver at least once.
 *
 * <p>Contract:
 * <ul>
 *   <li>An event is acknowledged, or marked processed, only after
 *       {@link EventHandler#handle} returned normally.</li>
 *   <li>When {@code handle} throws, the source retries that event later with
 *       backoff and goes on with other events.</li>
 *   <li>Events of a type outside {@link EventHandler#eventTypes()} may be
 *       skipped; a skipped event counts as processed.</li>
 *   <li>The same event always carries the same {@link NotificationEvent#id()}.</li>
 * </ul>
 *
 * @since 1.5.0
 */
public interface EventSource {

    /**
     * Start delivering events to {@code handler}, on threads of the source's
     * own. Returns once delivery has started.
     */
    void start(EventHandler handler);

    /** Stop delivering. An event being handled may finish; nothing new starts. */
    void stop();

    /** A short name for logs and metrics, unique among the application's sources. */
    String name();
}
