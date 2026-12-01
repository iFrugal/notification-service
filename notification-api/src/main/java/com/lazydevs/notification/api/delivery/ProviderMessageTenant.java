package com.lazydevs.notification.api.delivery;

import java.time.Instant;
import java.util.Objects;

/**
 * Which tenant a provider message was sent for (DD-39): the key a delivery
 * callback carries, {@code (providerName, providerMessageId)}, and the tenant
 * of the send. Channel-agnostic: nothing in it depends on the channel.
 *
 * @param providerName      the provider id, as in {@code NotificationResponse.provider()}
 * @param providerMessageId the provider's message id, as in {@code NotificationResponse.providerMessageId()}
 * @param tenantId          the tenant of the send
 * @param createdAt         when the mapping was recorded; the store keeps it for
 *                          its configured time to live from this instant
 * @since 1.4.0
 */
public record ProviderMessageTenant(String providerName, String providerMessageId, String tenantId,
                                    Instant createdAt) {

    public ProviderMessageTenant {
        requireText(providerName, "providerName");
        requireText(providerMessageId, "providerMessageId");
        requireText(tenantId, "tenantId");
        Objects.requireNonNull(createdAt, "createdAt");
    }

    private static void requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
