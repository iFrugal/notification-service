package com.lazydevs.notification.channel.whatsapp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lazydevs.notification.core.template.admin.TemplateCatalog;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The bindings of a {@link WhatsAppTemplateRegistry} as read-only templates of channel
 * {@code whatsapp} for the template admin service (DD-44).
 *
 * <p>Each binding is shown as JSON in the shape the template store reads (DD-38), so it can
 * be copied into a store draft unchanged:
 * <pre>
 * {
 *   "name" : "order_shipped",
 *   "language" : "en",
 *   "header" : [ "customerName" ],
 *   "body" : [ "customerName", "orderNumber" ],
 *   "buttons" : [ { "index" : 0, "subType" : "url", "variable" : "trackingToken" } ]
 * }
 * </pre>
 * Every field is always present, in this order; {@code header} and {@code body} list the
 * {@code templateData} keys of the placeholders {@code {{1}}, {{2}}, ...} in order.
 *
 * <p>Give it the registry under the template store, not a {@link StoreBackedWhatsAppTemplateRegistry}:
 * the admin service shows store bindings from the store itself, as overrides.
 *
 * @since 1.6.0
 */
public class WhatsAppTemplateCatalog implements TemplateCatalog {

    /** Channel of the catalog's templates. */
    public static final String CHANNEL = "whatsapp";

    private static final ObjectMapper JSON = new ObjectMapper();

    private final WhatsAppTemplateRegistry registry;

    /**
     * @param registry the registry whose {@link WhatsAppTemplateRegistry#tenants} and
     *                 {@link WhatsAppTemplateRegistry#listOwn} are shown
     */
    public WhatsAppTemplateCatalog(WhatsAppTemplateRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    /**
     * The catalog of a registry bean: for a {@link StoreBackedWhatsAppTemplateRegistry}, its
     * fallback, since the admin service reads the store's bindings itself.
     */
    public static WhatsAppTemplateCatalog of(WhatsAppTemplateRegistry registry) {
        return new WhatsAppTemplateCatalog(registry instanceof StoreBackedWhatsAppTemplateRegistry storeBacked
                ? storeBacked.fallback() : registry);
    }

    @Override
    public String channel() {
        return CHANNEL;
    }

    @Override
    public Set<String> tenants() {
        return registry.tenants();
    }

    @Override
    public Map<String, String> templates(String tenantId) {
        Map<String, String> templates = new LinkedHashMap<>();
        registry.listOwn(tenantId).forEach((id, binding) -> templates.put(id, toJson(binding)));
        return Collections.unmodifiableMap(templates);
    }

    /**
     * A binding as JSON in the shape documented on this class, pretty-printed as the admin
     * service's preview prints JSON.
     */
    public static String toJson(WhatsAppTemplateBinding binding) {
        ObjectNode node = JSON.createObjectNode();
        node.put("name", binding.name());
        node.put("language", binding.language());
        binding.header().forEach(node.putArray("header")::add);
        binding.body().forEach(node.putArray("body")::add);
        ArrayNode buttons = node.putArray("buttons");
        for (WhatsAppTemplateBinding.Button button : binding.buttons()) {
            buttons.addObject()
                    .put("index", button.index())
                    .put("subType", button.subType())
                    .put("variable", button.variable());
        }
        try {
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("A WhatsApp binding could not be written as JSON", e);
        }
    }
}
