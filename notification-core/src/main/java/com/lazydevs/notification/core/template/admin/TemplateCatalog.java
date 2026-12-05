package com.lazydevs.notification.core.template.admin;

import java.util.Map;
import java.util.Set;

/**
 * Read-only templates of one channel that are not FreeMarker files, such as WhatsApp
 * template bindings from configuration, for the {@link TemplateAdminService} (DD-44).
 *
 * <p>The admin service shows them like built-in files: the deploy-time baseline that store
 * overrides sit on top of. A catalog entry never becomes editable: writes are governed by
 * the channel's {@code editable-channels} setting and go to the template store as usual.
 * A channel module contributes one by declaring a bean of this type; without one the admin
 * service behaves as before.
 *
 * <p>Implementations must be thread-safe. Calls are made from admin operations only, never
 * from the send path.
 *
 * @since 1.6.0
 */
public interface TemplateCatalog {

    /** The channel, lower case, for example {@code whatsapp}. */
    String channel();

    /**
     * Tenants with entries of their own, without the default layer. May name a tenant whose
     * {@link #templates} turn out empty; never misses one that has some.
     */
    Set<String> tenants();

    /**
     * The entries of exactly one layer, without falling back to the default layer.
     *
     * @param tenantId the tenant, or {@code null} for the default layer
     * @return content by template id, in the channel's content type
     *         ({@link TemplateAdminService#contentTypeOf}); never {@code null}
     */
    Map<String, String> templates(String tenantId);
}
