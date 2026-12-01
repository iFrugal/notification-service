package com.lazydevs.notification.core.delivery;

import com.lazydevs.notification.api.delivery.DeliveryEventTenantResolver;
import com.lazydevs.notification.api.delivery.ProviderMessageTenant;
import com.lazydevs.notification.api.delivery.ProviderMessageTenantStore;

import java.util.Objects;
import java.util.Optional;

/**
 * The library's {@link DeliveryEventTenantResolver} (DD-39): the tenant the
 * {@link ProviderMessageTenantStore} recorded for the provider message when
 * it was sent.
 *
 * @since 1.4.0
 */
public class StoreDeliveryEventTenantResolver implements DeliveryEventTenantResolver {

    private final ProviderMessageTenantStore store;

    public StoreDeliveryEventTenantResolver(ProviderMessageTenantStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    @Override
    public Optional<String> tenantOf(String providerName, String providerMessageId) {
        return store.find(providerName, providerMessageId).map(ProviderMessageTenant::tenantId);
    }
}
