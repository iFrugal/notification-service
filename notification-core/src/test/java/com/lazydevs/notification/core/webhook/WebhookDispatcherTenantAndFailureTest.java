package com.lazydevs.notification.core.webhook;

import com.lazydevs.notification.api.delivery.DeliveryEvent;
import com.lazydevs.notification.api.delivery.DeliveryEventListener;
import com.lazydevs.notification.api.delivery.DeliveryEventStoreException;
import com.lazydevs.notification.api.delivery.DeliveryEventTenantResolver;
import com.lazydevs.notification.api.delivery.DeliveryStatus;
import com.lazydevs.notification.api.webhook.WebhookHandler;
import com.lazydevs.notification.api.webhook.WebhookRequest;
import com.lazydevs.notification.api.webhook.WebhookResponse;
import com.lazydevs.notification.core.config.NotificationProperties;
import com.lazydevs.notification.core.delivery.InMemoryDeliveryEventStore;
import lazydevs.persistence.connection.multitenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DD-39: the dispatcher binds the tenant a {@link DeliveryEventTenantResolver}
 * finds while listeners run, and with {@code failOnListenerError} turns a
 * failed event into HTTP 500.
 */
class WebhookDispatcherTenantAndFailureTest {

    private static final WebhookRequest POST = new WebhookRequest("POST", "status", null, null, new byte[0], null);

    private final List<String> tenantsSeen = new ArrayList<>();
    private final DeliveryEventListener tenantRecorder = event -> tenantsSeen.add(TenantContext.getTenantId());

    @AfterEach
    void resetTenant() {
        TenantContext.reset();
    }

    private static DeliveryEvent event(String messageId) {
        return new DeliveryEvent(Instant.EPOCH, "stub", messageId, messageId + ":e", DeliveryStatus.DELIVERED,
                null, null);
    }

    private static WebhookHandler handler(int status, DeliveryEvent... events) {
        return new WebhookHandler() {
            @Override
            public String id() {
                return "stub";
            }

            @Override
            public WebhookResponse handle(WebhookRequest request) {
                return WebhookResponse.json(status, "{\"status\":\"accepted\"}", List.of(events));
            }
        };
    }

    private static final DeliveryEventTenantResolver RESOLVER = (provider, messageId) ->
            Optional.ofNullable(Map.of("m-acme", "acme", "m-globex", "globex").get(messageId));

    private static WebhookDispatcher dispatcher(WebhookHandler handler, List<DeliveryEventListener> listeners,
                                                DeliveryEventTenantResolver resolver, boolean failOnError) {
        return new WebhookDispatcher(List.of(handler), listeners, Optional.empty(), resolver, failOnError);
    }

    @Test
    void resolvedTenantIsBoundPerEvent_andThePreviousTenantRestored() {
        TenantContext.setTenantId("caller");
        WebhookDispatcher dispatcher = dispatcher(
                handler(200, event("m-acme"), event("m-unknown"), event("m-globex")),
                List.of(tenantRecorder), RESOLVER, false);

        WebhookResponse response = dispatcher.dispatch("stub", POST);

        assertThat(response.status()).isEqualTo(200);
        // An unknown message keeps the caller's tenant, as before 1.4.0.
        assertThat(tenantsSeen).containsExactly("acme", "caller", "globex");
        assertThat(TenantContext.getTenantId()).isEqualTo("caller");
    }

    @Test
    void noTenantBefore_noTenantAfter() {
        dispatcher(handler(200, event("m-acme")), List.of(tenantRecorder), RESOLVER, false).dispatch("stub", POST);

        assertThat(tenantsSeen).containsExactly("acme");
        assertThat(TenantContext.getTenantId()).isNull();
    }

    @Test
    void noResolver_listenersRunWithTheCallersTenant() {
        dispatcher(handler(200, event("m-acme")), List.of(tenantRecorder), null, false).dispatch("stub", POST);

        assertThat(tenantsSeen).containsExactly((String) null);
    }

    @Test
    void storeWritesTheResolvedTenantsEvents() {
        InMemoryDeliveryEventStore store = new InMemoryDeliveryEventStore(new NotificationProperties());
        List<String> storeTenants = new ArrayList<>();
        DeliveryEventListener spy = event -> storeTenants.add(TenantContext.getTenantId());

        dispatcher(handler(200, event("m-acme")), List.of(store, spy), RESOLVER, true).dispatch("stub", POST);

        assertThat(store.size()).isEqualTo(1);
        assertThat(storeTenants).containsExactly("acme");
    }

    @Test
    void listenerFailure_defaultMode_keepsTheHandlersAnswer() {
        DeliveryEventListener broken = event -> {
            throw new IllegalStateException("boom");
        };

        WebhookResponse response = dispatcher(handler(200, event("m-acme")),
                List.of(broken, tenantRecorder), RESOLVER, false).dispatch("stub", POST);

        assertThat(response.status()).isEqualTo(200);
        assertThat(tenantsSeen).containsExactly("acme");
    }

    @Test
    void listenerFailure_failMode_is500WithAGenericBody_afterTheOtherListenersRan() {
        DeliveryEventListener broken = event -> {
            throw new IllegalStateException("secret detail");
        };

        WebhookResponse response = dispatcher(handler(200, event("m-acme"), event("m-globex")),
                List.of(broken, tenantRecorder), RESOLVER, true).dispatch("stub", POST);

        assertThat(response.status()).isEqualTo(500);
        assertThat(response.body()).isEqualTo(WebhookDispatcher.EVENT_FAILED_BODY).doesNotContain("secret");
        assertThat(response.events()).isEmpty();
        assertThat(tenantsSeen).containsExactly("acme", "globex");
    }

    @Test
    void failMode_usesAddOrThrow_soAFailingStoreIs500() {
        InMemoryDeliveryEventStore failing = new InMemoryDeliveryEventStore(new NotificationProperties()) {
            @Override
            public void addOrThrow(DeliveryEvent event) {
                throw new DeliveryEventStoreException("Failed to record delivery event", new RuntimeException("db"));
            }
        };

        assertThat(dispatcher(handler(200, event("m-acme")), List.of(failing), RESOLVER, true)
                .dispatch("stub", POST).status()).isEqualTo(500);
        // add() never throws: without fail mode the store failure is invisible to the provider.
        assertThat(dispatcher(handler(200, event("m-acme")), List.of(failing), RESOLVER, false)
                .dispatch("stub", POST).status()).isEqualTo(200);
    }

    @Test
    void resolverFailure_handlesTheEventWithoutTenant_andFailsOnlyInFailMode() {
        DeliveryEventTenantResolver broken = (provider, messageId) -> {
            throw new IllegalStateException("lookup down");
        };

        WebhookResponse lenient = dispatcher(handler(200, event("m-acme")), List.of(tenantRecorder), broken, false)
                .dispatch("stub", POST);
        WebhookResponse strict = dispatcher(handler(200, event("m-acme")), List.of(tenantRecorder), broken, true)
                .dispatch("stub", POST);

        assertThat(lenient.status()).isEqualTo(200);
        assertThat(strict.status()).isEqualTo(500);
        assertThat(tenantsSeen).containsExactly(null, null);
    }

    @Test
    void failMode_keepsANon2xxAnswerOfTheHandler() {
        DeliveryEventListener broken = event -> {
            throw new IllegalStateException("boom");
        };

        assertThat(dispatcher(handler(400, event("m-acme")), List.of(broken), RESOLVER, true)
                .dispatch("stub", POST).status()).isEqualTo(400);
    }
}
