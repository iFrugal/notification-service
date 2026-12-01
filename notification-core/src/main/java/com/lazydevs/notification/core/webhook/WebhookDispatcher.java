package com.lazydevs.notification.core.webhook;

import com.lazydevs.notification.api.delivery.DeliveryEvent;
import com.lazydevs.notification.api.delivery.DeliveryEventListener;
import com.lazydevs.notification.api.delivery.DeliveryEventStore;
import com.lazydevs.notification.api.delivery.DeliveryEventTenantResolver;
import com.lazydevs.notification.api.util.PiiMasking;
import com.lazydevs.notification.api.webhook.WebhookHandler;
import com.lazydevs.notification.api.webhook.WebhookRequest;
import com.lazydevs.notification.api.webhook.WebhookResponse;
import com.lazydevs.notification.core.metrics.NotificationMetrics;
import lazydevs.persistence.connection.multitenant.TenantContext;
import lombok.extern.slf4j.Slf4j;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Routes a provider callback to the {@link WebhookHandler} registered under
 * its id and hands the parsed events to every {@link DeliveryEventListener}
 * (DD-36).
 *
 * <p>Servlet-free, so any HTTP layer can mount it: the REST module's
 * {@code WebhookController} does, and an application without that module
 * calls {@link #dispatch(String, WebhookRequest)} from its own endpoint.
 *
 * <ul>
 *   <li>An unknown handler id is HTTP 404: a URL registered with a provider
 *       that nothing serves should be loud, not a silent 200.</li>
 *   <li>A handler that throws is HTTP 500, logged; the provider will retry.</li>
 *   <li>A signature-rejected answer counts in
 *       {@code notification.webhook.signature.failed.total{provider=<id>}}.</li>
 *   <li>Every event counts in
 *       {@code notification.delivery-events.received.total{provider, status}}
 *       and goes to every listener, in order, on the calling thread. A listener
 *       that throws is logged and skipped; the provider still gets the
 *       handler's answer, so a broken listener cannot make it retry forever.</li>
 *   <li>With a {@link DeliveryEventTenantResolver} (DD-39), the tenant it finds
 *       for the event's provider message is bound as the current
 *       {@code TenantContext} tenant while the listeners run, and the previous
 *       tenant restored afterwards. No resolver, or no tenant found: the
 *       listeners run with the calling thread's tenant, as before 1.4.0.</li>
 *   <li>With {@code failOnListenerError} (DD-39), a {@link DeliveryEventStore}
 *       listener is written with {@link DeliveryEventStore#addOrThrow}, and a
 *       listener, store or resolver failure turns a 2xx answer into HTTP 500
 *       with a generic body, so the provider retries. The other listeners still
 *       run first. Stores de-duplicate a retried event by its provider event id.</li>
 * </ul>
 *
 * @since 1.2.2
 */
@Slf4j
public class WebhookDispatcher {

    /** Body of the 404 answer for an id no handler serves. */
    static final String NOT_FOUND_BODY = "{\"error\":\"no webhook handler is registered for this path\"}";

    /** Body of the 500 answer when a handler throws. */
    static final String HANDLER_FAILED_BODY = "{\"error\":\"webhook handler failed\"}";

    /** Body of the 500 answer when an event could not be handled, with {@code failOnListenerError}. */
    static final String EVENT_FAILED_BODY = "{\"error\":\"webhook event could not be recorded\"}";

    private static final int MAX_LOGGED_LENGTH = 64;

    private static final Pattern HANDLER_ID = Pattern.compile("[a-z0-9][a-z0-9-]*");

    private final Map<String, WebhookHandler> handlers;
    private final Iterable<DeliveryEventListener> listeners;
    private final Optional<NotificationMetrics> metrics;
    private final DeliveryEventTenantResolver tenantResolver;
    private final boolean failOnListenerError;

    /**
     * The 1.2.2 constructor: no tenant resolution, listener failures are logged.
     *
     * @param handlers  the handlers; ids must be unique and match {@code [a-z0-9][a-z0-9-]*}
     * @param listeners the listeners, iterated on every dispatch (a lazy
     *                  {@code Iterable} lets them be resolved after this dispatcher is built)
     * @param metrics   the metrics, when Micrometer is present
     * @throws IllegalStateException when two handlers share an id or an id is malformed
     */
    public WebhookDispatcher(Collection<? extends WebhookHandler> handlers,
                             Iterable<DeliveryEventListener> listeners,
                             Optional<NotificationMetrics> metrics) {
        this(handlers, listeners, metrics, null, false);
    }

    /**
     * @param handlers            the handlers; ids must be unique and match {@code [a-z0-9][a-z0-9-]*}
     * @param listeners           the listeners, iterated on every dispatch
     * @param metrics             the metrics, when Micrometer is present
     * @param tenantResolver      finds the tenant of each event's provider message,
     *                            or {@code null} for none
     * @param failOnListenerError answer 500 when an event could not be handled
     * @throws IllegalStateException when two handlers share an id or an id is malformed
     * @since 1.4.0
     */
    public WebhookDispatcher(Collection<? extends WebhookHandler> handlers,
                             Iterable<DeliveryEventListener> listeners,
                             Optional<NotificationMetrics> metrics,
                             DeliveryEventTenantResolver tenantResolver,
                             boolean failOnListenerError) {
        this.handlers = index(handlers);
        this.listeners = Objects.requireNonNull(listeners, "listeners");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.tenantResolver = tenantResolver;
        this.failOnListenerError = failOnListenerError;
        log.info("Webhook handlers registered: {}; tenant resolution: {}; fail on listener error: {}",
                this.handlers.keySet(), tenantResolver != null, failOnListenerError);
    }

    /** @return the registered handler ids, in registration order */
    public Set<String> handlerIds() {
        return handlers.keySet();
    }

    /**
     * Handle one callback.
     *
     * @param handlerId the handler id, the first path segment below the webhooks base path
     * @param request   the callback
     * @return the answer for the provider, never {@code null}
     */
    public WebhookResponse dispatch(String handlerId, WebhookRequest request) {
        Objects.requireNonNull(request, "request");
        WebhookHandler handler = handlerId == null ? null : handlers.get(handlerId);
        if (handler == null) {
            log.warn("Webhook callback for unknown handler '{}'", sanitize(handlerId));
            return WebhookResponse.json(404, NOT_FOUND_BODY);
        }
        WebhookResponse response;
        try {
            response = handler.handle(request);
        } catch (RuntimeException e) {
            log.error("Webhook handler '{}' threw on {} {}: {}", handler.id(), request.method(),
                    sanitize(request.subPath()), PiiMasking.redact(e.toString()));
            return WebhookResponse.json(500, HANDLER_FAILED_BODY);
        }
        if (response == null) {
            log.error("Webhook handler '{}' returned no response", handler.id());
            return WebhookResponse.json(500, HANDLER_FAILED_BODY);
        }
        if (response.signatureRejected()) {
            metrics.ifPresent(m -> m.recordWebhookSignatureFailed(handler.id()));
        }
        boolean allHandled = true;
        for (DeliveryEvent event : response.events()) {
            allHandled &= publish(event);
        }
        if (!allHandled && failOnListenerError && isSuccess(response.status())) {
            // The provider retries a 5xx; the details stay in the log.
            return WebhookResponse.json(500, EVENT_FAILED_BODY);
        }
        return response;
    }

    /**
     * Hand one event to every listener, in the tenant of its provider message
     * when a resolver finds one.
     *
     * @return whether every listener (and the resolver) handled it
     */
    private boolean publish(DeliveryEvent event) {
        metrics.ifPresent(m -> m.recordDeliveryEventReceived(event.providerName(), event.status()));
        TenantLookup lookup = resolveTenant(event);
        if (lookup.tenant() == null) {
            return notifyListeners(event) && lookup.ok();
        }
        String previous = TenantContext.getTenantId();
        TenantContext.setTenantId(lookup.tenant());
        try {
            return notifyListeners(event);
        } finally {
            if (previous == null) {
                TenantContext.reset();
            } else {
                TenantContext.setTenantId(previous);
            }
        }
    }

    private boolean notifyListeners(DeliveryEvent event) {
        boolean allHandled = true;
        for (DeliveryEventListener listener : listeners) {
            try {
                if (failOnListenerError && listener instanceof DeliveryEventStore store) {
                    store.addOrThrow(event);
                } else {
                    listener.onEvent(event);
                }
            } catch (RuntimeException e) {
                // The SPI contract is "must not throw"; trust nothing, so a bad
                // listener cannot break the callback. Without failOnListenerError
                // the provider still gets the handler's answer.
                allHandled = false;
                log.warn("DeliveryEventListener {} threw on a {} event from {}, continuing: {}",
                        listener.getClass().getSimpleName(), event.status(), sanitize(event.providerName()),
                        PiiMasking.redact(rootMessage(e)));
            }
        }
        return allHandled;
    }

    /** The tenant of the event's provider message; {@code ok=false} when the resolver failed. */
    private record TenantLookup(String tenant, boolean ok) {
    }

    private TenantLookup resolveTenant(DeliveryEvent event) {
        if (tenantResolver == null) {
            return new TenantLookup(null, true);
        }
        try {
            String tenant = tenantResolver.tenantOf(event.providerName(), event.providerMessageId())
                    .filter(t -> !t.isBlank())
                    .orElse(null);
            if (tenant == null) {
                log.debug("No tenant known for a {} event from {}", event.status(), sanitize(event.providerName()));
            }
            return new TenantLookup(tenant, true);
        } catch (RuntimeException e) {
            log.warn("DeliveryEventTenantResolver {} threw on a {} event from {}, handling it without a tenant: {}",
                    tenantResolver.getClass().getSimpleName(), event.status(), sanitize(event.providerName()),
                    PiiMasking.redact(rootMessage(e)));
            return new TenantLookup(null, false);
        }
    }

    /** The exception and, when wrapped, its cause: a store's message names the operation, the cause the reason. */
    private static String rootMessage(RuntimeException e) {
        Throwable cause = e.getCause();
        return cause == null || cause == e ? e.toString() : e + " (cause: " + cause + ")";
    }

    private static boolean isSuccess(int status) {
        return status >= 200 && status < 300;
    }

    private static Map<String, WebhookHandler> index(Collection<? extends WebhookHandler> handlers) {
        Map<String, WebhookHandler> byId = new LinkedHashMap<>();
        if (handlers == null) {
            return Collections.unmodifiableMap(byId);
        }
        for (WebhookHandler handler : handlers) {
            String id = handler.id();
            if (id == null || !HANDLER_ID.matcher(id).matches()) {
                throw new IllegalStateException("WebhookHandler " + handler.getClass().getName()
                        + " has an invalid id '" + id + "'; use lowercase letters, digits and '-'");
            }
            WebhookHandler existing = byId.putIfAbsent(id, handler);
            if (existing != null) {
                throw new IllegalStateException("Two WebhookHandlers with id '" + id + "': "
                        + existing.getClass().getName() + " and " + handler.getClass().getName());
            }
        }
        return Collections.unmodifiableMap(byId);
    }

    /** Strips control characters and caps the length: the value comes from the URL. */
    private static String sanitize(String s) {
        if (s == null) {
            return "null";
        }
        String clean = s.replaceAll("\\p{Cntrl}", "_");
        return clean.length() > MAX_LOGGED_LENGTH ? clean.substring(0, MAX_LOGGED_LENGTH) + "..." : clean;
    }
}
