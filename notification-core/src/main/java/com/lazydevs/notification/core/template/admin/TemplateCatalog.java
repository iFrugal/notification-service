package com.lazydevs.notification.core.template.admin;

import com.lazydevs.notification.api.template.TemplateKey;

import java.util.Map;
import java.util.Optional;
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
 * <p>A catalog may also describe its content beyond the JSON, for example a WhatsApp binding
 * with the wording its provider approved (DD-45), through {@link #preview}, {@link #refresh}
 * and {@link #sampleModel}. Their defaults add nothing, so the admin service behaves as in
 * 1.6.0 for a catalog that does not implement them.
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

    /**
     * A structured preview of {@code content}, returned as the
     * {@link TemplateCheckResult#payload() payload} of {@link TemplateAdminService#preview}.
     * Must not throw; may be slow (a provider lookup), so it is never called by validate or publish.
     *
     * @param key     the template and layer previewed
     * @param content the content, already known to be a JSON object for {@code json} channels
     * @param model   the sample model, never {@code null}
     * @return the payload, empty for none (the default)
     * @since 1.7.0
     */
    default Optional<Object> preview(TemplateKey key, String content, Map<String, Object> model) {
        return Optional.empty();
    }

    /**
     * Like {@link #preview}, after dropping anything cached about {@code content} from outside,
     * such as a provider's template definition. The default is {@link #preview}.
     *
     * @param key     the template and layer
     * @param content the content
     * @param model   the sample model, never {@code null}
     * @return the payload, empty for none
     * @since 1.7.0
     */
    default Optional<Object> refresh(TemplateKey key, String content, Map<String, Object> model) {
        return preview(key, content, model);
    }

    /**
     * A sample model for {@code content} when neither the store nor the
     * {@link TemplateSampleProvider} has one, for example the variable keys of a WhatsApp
     * binding with empty values.
     *
     * @param content the content
     * @return the model, empty for none (the default); never {@code null}
     * @since 1.7.0
     */
    default Map<String, Object> sampleModel(String content) {
        return Map.of();
    }

    /**
     * {@link #sampleModel(String)} for {@code key}'s layer, which the admin service calls; a catalog
     * whose sample values depend on the tenant, such as a WhatsApp binding filled with the example
     * values its provider stores for the tenant's template (DD-45), overrides this one. Must not
     * throw; may be slow on a cold cache, since it may ask a provider.
     *
     * @param key     the template and layer
     * @param content the content
     * @return the model, empty for none; never {@code null}. The default is {@link #sampleModel(String)}.
     * @since 1.7.1
     */
    default Map<String, Object> sampleModel(TemplateKey key, String content) {
        return sampleModel(content);
    }
}
