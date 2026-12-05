package com.lazydevs.notification.channel.whatsapp;

import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Maps a caller's logical template id onto the WhatsApp template approved at
 * the provider, and names the request variables that fill it (DD-35).
 *
 * <p>Lookup is tenant first, then the {@value #DEFAULT_TENANT} tenant, like the
 * {@code .ftl} lookup of the other channels. The default implementation,
 * {@link PropertiesWhatsAppTemplateRegistry}, reads
 * {@code notification.whatsapp.templates.<tenant>.<templateId>}; declare a bean
 * of this type to read the mapping from somewhere else, for example a database.
 *
 * <p>The listing methods ({@link #tenants}, {@link #listOwn}, {@link #list}) are
 * read-only and optional (DD-44): their defaults list nothing, so a registry that
 * only implements {@link #find} keeps working and simply shows no bindings.
 *
 * <p>Implementations must be thread-safe; {@link #find} runs on every send.
 *
 * @since 1.2.2
 */
@FunctionalInterface
public interface WhatsAppTemplateRegistry {

    /** Tenant id whose entries apply to every tenant without its own. */
    String DEFAULT_TENANT = "default";

    /**
     * @param tenantId   the request's tenant, may be {@code null}
     * @param templateId the logical template id ({@code templateId}, else {@code notificationType})
     * @return the binding, empty when neither the tenant nor the default tenant has one
     */
    Optional<WhatsAppTemplateBinding> find(String tenantId, String templateId);

    /**
     * Tenants that have bindings of their own, without the {@value #DEFAULT_TENANT} tenant.
     * May name a tenant whose own bindings turn out empty; never misses one that has some.
     *
     * @return tenant ids, sorted; empty by default
     * @since 1.6.0
     */
    default Set<String> tenants() {
        return Set.of();
    }

    /**
     * The bindings of exactly one layer, without the default-tenant fallback.
     *
     * @param tenantId the tenant; {@code null} or {@value #DEFAULT_TENANT} for the default layer
     * @return bindings by logical template id, sorted by id; empty by default
     * @since 1.6.0
     */
    default Map<String, WhatsAppTemplateBinding> listOwn(String tenantId) {
        return Map.of();
    }

    /**
     * The effective bindings for a tenant: what {@link #find} returns for each template id
     * that has a binding, so {@code list(t).get(id)} equals {@code find(t, id).orElse(null)}.
     * The default overlays the tenant's {@link #listOwn own} bindings on the default layer's;
     * a registry whose {@code find} does more than that overrides this too.
     *
     * @param tenantId the tenant; {@code null} or {@value #DEFAULT_TENANT} for the default layer alone
     * @return bindings by logical template id, sorted by id; empty when {@link #listOwn} is not implemented
     * @since 1.6.0
     */
    default Map<String, WhatsAppTemplateBinding> list(String tenantId) {
        Map<String, WhatsAppTemplateBinding> effective = new TreeMap<>(listOwn(null));
        if (!isDefaultTenant(tenantId)) {
            effective.putAll(listOwn(tenantId));
        }
        return Collections.unmodifiableMap(effective);
    }

    /**
     * Whether {@code tenantId} names the default layer: {@code null} or {@value #DEFAULT_TENANT}.
     * Any other value, blank included, is a tenant of its own, as in {@link #find}.
     *
     * @since 1.6.0
     */
    static boolean isDefaultTenant(String tenantId) {
        return tenantId == null || DEFAULT_TENANT.equals(tenantId);
    }
}
