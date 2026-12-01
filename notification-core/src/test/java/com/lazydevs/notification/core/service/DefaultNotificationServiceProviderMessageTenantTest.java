package com.lazydevs.notification.core.service;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.NotificationStatus;
import com.lazydevs.notification.api.channel.NotificationProvider;
import com.lazydevs.notification.api.channel.RenderedContent;
import com.lazydevs.notification.api.delivery.DeliveryEvent;
import com.lazydevs.notification.api.delivery.DeliveryEventListener;
import com.lazydevs.notification.api.delivery.DeliveryStatus;
import com.lazydevs.notification.api.delivery.ProviderMessageTenant;
import com.lazydevs.notification.api.delivery.ProviderMessageTenantStore;
import com.lazydevs.notification.api.model.EmailRecipient;
import com.lazydevs.notification.api.model.FailureType;
import com.lazydevs.notification.api.model.NotificationRequest;
import com.lazydevs.notification.api.model.SendResult;
import com.lazydevs.notification.api.util.MessageScrubber;
import com.lazydevs.notification.api.webhook.WebhookHandler;
import com.lazydevs.notification.api.webhook.WebhookRequest;
import com.lazydevs.notification.api.webhook.WebhookResponse;
import com.lazydevs.notification.core.config.NotificationProperties;
import com.lazydevs.notification.core.delivery.InMemoryProviderMessageTenantStore;
import com.lazydevs.notification.core.delivery.StoreDeliveryEventTenantResolver;
import com.lazydevs.notification.core.provider.ProviderRegistry;
import com.lazydevs.notification.core.template.NotificationTemplateEngine;
import com.lazydevs.notification.core.webhook.WebhookDispatcher;
import lazydevs.persistence.connection.multitenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * DD-39: the send path records which tenant each provider message belongs
 * to, and a delivery callback for it is then stored in that tenant.
 */
@ExtendWith(MockitoExtension.class)
class DefaultNotificationServiceProviderMessageTenantTest {

    private static final Instant NOW = Instant.parse("2026-11-26T10:00:00Z");

    @Mock ProviderRegistry providerRegistry;
    @Mock NotificationTemplateEngine templateEngine;
    @Mock NotificationProvider provider;

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final InMemoryProviderMessageTenantStore tenants =
            new InMemoryProviderMessageTenantStore(Duration.ofHours(24), 100, clock);

    @BeforeEach
    void setUp() {
        lenient().when(templateEngine.render(any())).thenReturn(new RenderedContent("s", "b", null, "WELCOME"));
        lenient().when(providerRegistry.getProvider(anyString(), any(Channel.class), any())).thenReturn(provider);
        lenient().when(provider.getProviderName()).thenReturn("ses");
    }

    @AfterEach
    void resetTenant() {
        TenantContext.reset();
    }

    private DefaultNotificationService service(ProviderMessageTenantStore store) {
        NotificationProperties properties = new NotificationProperties();
        properties.getIdempotency().setEnabled(false);
        return new DefaultNotificationService(properties, providerRegistry, templateEngine, new NoOpAuditService(),
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
                NotificationServiceExtensions.of(MessageScrubber.placeholders(), clock)
                        .withProviderMessageTenants(store));
    }

    private static NotificationRequest request(String tenant) {
        return NotificationRequest.builder()
                .tenantId(tenant)
                .notificationType("WELCOME")
                .channel(Channel.EMAIL)
                .recipient(new EmailRecipient(null, "user@example.com", null, null, null, null))
                .build();
    }

    @Test
    void successfulSend_recordsTheTenantOfItsProviderMessage() {
        when(provider.send(any(), any())).thenReturn(SendResult.success("m-1"));

        service(tenants).send(request("acme"));

        assertThat(tenants.find("ses", "m-1")).contains(new ProviderMessageTenant("ses", "m-1", "acme", NOW));
    }

    @Test
    void tenantFromTheContext_isRecorded() {
        when(provider.send(any(), any())).thenReturn(SendResult.success("m-2"));
        TenantContext.setTenantId("globex");

        service(tenants).send(request(null));

        assertThat(tenants.find("ses", "m-2")).get().extracting(ProviderMessageTenant::tenantId)
                .isEqualTo("globex");
    }

    @Test
    void failedSendWithAProviderMessageId_isRecorded_withoutOne_isNot() {
        when(provider.send(any(), any()))
                .thenReturn(SendResult.failure("TIMEOUT", "read timed out", FailureType.AMBIGUOUS, "m-3"))
                .thenReturn(SendResult.failure("BAD", "rejected"));
        DefaultNotificationService service = service(tenants);

        service.send(request("acme"));
        service.send(request("acme"));

        assertThat(tenants.find("ses", "m-3")).isPresent();
    }

    @Test
    void aFailingStore_neverFailsTheSend() {
        when(provider.send(any(), any())).thenReturn(SendResult.success("m-4"));
        ProviderMessageTenantStore broken = new ProviderMessageTenantStore() {
            @Override
            public void record(ProviderMessageTenant mapping) {
                throw new IllegalStateException("database down");
            }

            @Override
            public Optional<ProviderMessageTenant> find(String providerName, String providerMessageId) {
                return Optional.empty();
            }
        };

        assertThat(service(broken).send(request("acme")).status()).isEqualTo(NotificationStatus.SENT);
    }

    @Test
    void sendThenCallback_listenersRunInTheSendersTenant() {
        when(provider.send(any(), any())).thenReturn(SendResult.success("m-5"));
        service(tenants).send(request("acme"));
        List<String> seen = new ArrayList<>();
        DeliveryEventListener listener = event -> seen.add(TenantContext.getTenantId());
        WebhookHandler ses = new WebhookHandler() {
            @Override
            public String id() {
                return "ses";
            }

            @Override
            public WebhookResponse handle(WebhookRequest request) {
                return WebhookResponse.json(200, "{}", List.of(new DeliveryEvent(NOW, "ses", "m-5", "e-1",
                        DeliveryStatus.DELIVERED, null, null)));
            }
        };
        WebhookDispatcher dispatcher = new WebhookDispatcher(List.of(ses), List.of(listener), Optional.empty(),
                new StoreDeliveryEventTenantResolver(tenants), false);

        dispatcher.dispatch("ses", new WebhookRequest("POST", "sns", null, null, new byte[0], null));

        assertThat(seen).containsExactly("acme");
        assertThat(TenantContext.getTenantId()).isNull();
    }
}
