package com.lazydevs.notification.channel.whatsapp.meta;

import java.util.Optional;

/**
 * Finds the {@link MetaTemplateConnection} of a tenant for {@link MetaTemplateDefinitionSource}
 * (DD-45). The default, {@link PropertiesMetaTemplateConnectionResolver}, reads the tenant's
 * Meta provider properties and its {@link MetaCredentialsProvider}; declare a bean of this type
 * to resolve connections another way.
 *
 * <p>Implementations must be thread-safe. An exception thrown here makes the lookup
 * {@code UNAVAILABLE}; it never reaches the admin API.
 *
 * @since 1.7.0
 */
@FunctionalInterface
public interface MetaTemplateConnectionResolver {

    /**
     * @param tenantId the tenant; {@code null} or {@code default} for the default tenant
     * @return the connection, empty when the tenant has no WhatsApp Business Account configured
     */
    Optional<MetaTemplateConnection> resolve(String tenantId);
}
