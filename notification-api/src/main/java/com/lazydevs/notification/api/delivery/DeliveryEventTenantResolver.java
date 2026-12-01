package com.lazydevs.notification.api.delivery;

import java.util.Optional;

/**
 * Finds the tenant a provider message was sent for, so a delivery callback,
 * which arrives without a tenant, is handled in that tenant's scope (DD-39).
 *
 * <p>When a resolver bean exists, the webhook dispatcher asks it once per
 * event and binds the answer as the current tenant ({@code TenantContext})
 * while the {@link DeliveryEventStore} and the other
 * {@link DeliveryEventListener}s handle the event, so tenant-scoped stores
 * write the right tenant. Without a resolver, or when it answers empty,
 * listeners run with whatever tenant the calling thread has, as before 1.4.0.
 *
 * <p>The library registers one backed by the {@link ProviderMessageTenantStore}
 * when {@code notification.webhooks.tenant-resolution.enabled=true}; an
 * application can declare its own instead, for example over its own
 * dispatch table.
 *
 * <p>Called without a tenant bound. Implementations should not throw: a
 * failure is logged and the event handled without a tenant, unless
 * {@code notification.webhooks.fail-on-listener-error=true}, where it fails
 * the callback with HTTP 500 so the provider retries.
 *
 * @since 1.4.0
 */
@FunctionalInterface
public interface DeliveryEventTenantResolver {

    /**
     * @param providerName      the provider id, as in {@link DeliveryEvent#providerName()}
     * @param providerMessageId the provider's message id, as in {@link DeliveryEvent#providerMessageId()}
     * @return the tenant the message was sent for, or empty when unknown
     */
    Optional<String> tenantOf(String providerName, String providerMessageId);
}
