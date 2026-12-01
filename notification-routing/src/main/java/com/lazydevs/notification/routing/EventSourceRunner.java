package com.lazydevs.notification.routing;

import com.lazydevs.notification.api.routing.EventHandler;
import com.lazydevs.notification.api.routing.EventSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Starts every {@link EventSource} with the router when the application
 * starts, and stops them when it stops.
 */
@Slf4j
public class EventSourceRunner implements SmartLifecycle {

    private final List<EventSource> sources;
    private final EventHandler handler;
    private final List<EventSource> started = new ArrayList<>();

    public EventSourceRunner(List<? extends EventSource> sources, EventHandler handler) {
        this.sources = List.copyOf(sources);
        this.handler = Objects.requireNonNull(handler, "handler");
    }

    @Override
    public synchronized void start() {
        if (!started.isEmpty()) {
            return;
        }
        if (sources.isEmpty()) {
            log.warn("notification.routing.enabled=true but no EventSource is configured; no event will be routed."
                    + " Enable one, for example notification.routing.source.jdbc-outbox.enabled=true.");
        }
        for (EventSource source : sources) {
            source.start(handler);
            started.add(source);
            log.info("Event source started: {}", source.name());
        }
    }

    @Override
    public synchronized void stop() {
        for (EventSource source : started.reversed()) {
            try {
                source.stop();
                log.info("Event source stopped: {}", source.name());
            } catch (RuntimeException e) {
                log.warn("Event source {} failed to stop: {}", source.name(), e.toString());
            }
        }
        started.clear();
    }

    @Override
    public synchronized boolean isRunning() {
        return !started.isEmpty();
    }

    /** The sources, in start order. */
    public List<EventSource> sources() {
        return sources;
    }
}
