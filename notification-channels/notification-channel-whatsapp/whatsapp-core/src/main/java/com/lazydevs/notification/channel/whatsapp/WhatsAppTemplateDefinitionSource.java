package com.lazydevs.notification.channel.whatsapp;

/**
 * Reads approved template definitions from the WhatsApp provider (DD-45), so an admin UI can
 * show the wording and the approval state behind a {@link WhatsAppTemplateBinding}.
 *
 * <p>This is the read side of the template approval client sketched in DD-38; a later submit
 * side sends a {@link WhatsAppTemplateDefinition} for approval next to it. The send path never
 * calls it: it serves admin operations only.
 *
 * <p>Implementations must be thread-safe, must never throw from these methods (every failure is
 * a {@link WhatsAppTemplateLookup} outcome), should cache, and must bound the time a lookup
 * takes. {@code whatsapp-provider-meta} implements it over the Graph API.
 *
 * @since 1.7.0
 */
public interface WhatsAppTemplateDefinitionSource {

    /**
     * The definition of one template in one language.
     *
     * @param tenantId the tenant whose provider account is asked; {@code null} or
     *                 {@code default} for the default tenant
     * @param name     the template name, as in {@link WhatsAppTemplateBinding#name()}
     * @param language the language code, as in {@link WhatsAppTemplateBinding#language()}
     * @return the outcome, never {@code null}
     */
    WhatsAppTemplateLookup find(String tenantId, String name, String language);

    /**
     * Forget what is cached for one template, so the next {@link #find} asks the provider.
     * The default does nothing, for a source without a cache.
     *
     * @param tenantId the tenant, as for {@link #find}
     * @param name     the template name
     * @param language the language code
     */
    default void evict(String tenantId, String name, String language) {
    }

    /**
     * Ask the provider again, bypassing the cache: {@link #evict} then {@link #find}.
     *
     * @param tenantId the tenant, as for {@link #find}
     * @param name     the template name
     * @param language the language code
     * @return the fresh outcome, never {@code null}
     */
    default WhatsAppTemplateLookup refresh(String tenantId, String name, String language) {
        evict(tenantId, name, language);
        return find(tenantId, name, language);
    }
}
