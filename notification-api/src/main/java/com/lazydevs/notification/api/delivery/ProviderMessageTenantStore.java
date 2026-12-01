package com.lazydevs.notification.api.delivery;

import java.util.Optional;

/**
 * Remembers which tenant each provider message was sent for, so a delivery
 * callback can be handled in that tenant's scope (DD-39).
 *
 * <p>With {@code notification.webhooks.tenant-resolution.enabled=true} the
 * send path records a {@link ProviderMessageTenant} for every send whose
 * result carries a provider message id, and the library's
 * {@link DeliveryEventTenantResolver} reads it back. The library ships an
 * in-memory store (notification-core) and a JDBC store
 * (notification-store-jdbc, table {@code <prefix>provider_message}); an
 * application can declare its own bean instead, for example one over its own
 * dispatch table.
 *
 * <p>A store keeps a mapping for a time to live of its own
 * ({@code notification.webhooks.tenant-resolution.ttl} for the shipped
 * stores) counted from {@link ProviderMessageTenant#createdAt()}; after that
 * {@link #find} no longer returns it.
 *
 * @since 1.4.0
 */
public interface ProviderMessageTenantStore {

    /**
     * Remember a mapping. A live mapping for the same
     * {@code (providerName, providerMessageId)} is kept as it is: a provider
     * message id belongs to one send, and a second claim must not move it to
     * another tenant. An expired one is replaced.
     *
     * <p>Called on the send path after the provider answered. An
     * implementation may throw when the backend refuses or fails the write
     * (an outage, a row-level security policy); the send path logs and
     * swallows it, so a store error never fails a send. A live mapping that
     * is kept is not an error and must not throw.
     *
     * @param mapping the mapping, never {@code null}
     */
    void record(ProviderMessageTenant mapping);

    /**
     * Look up the live mapping of a provider message. Called without a tenant
     * bound: a store under row-level security must allow this lookup.
     *
     * @param providerName      the provider id
     * @param providerMessageId the provider's message id
     * @return the mapping, or empty when unknown or expired
     */
    Optional<ProviderMessageTenant> find(String providerName, String providerMessageId);
}
