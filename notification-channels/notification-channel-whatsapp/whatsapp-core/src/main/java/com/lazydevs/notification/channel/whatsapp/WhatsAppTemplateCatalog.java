package com.lazydevs.notification.channel.whatsapp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lazydevs.notification.api.template.TemplateKey;
import com.lazydevs.notification.core.template.admin.TemplateCatalog;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
 * <p>With a {@link WhatsAppTemplateDefinitionSource} (DD-45) a preview also returns a
 * {@link WhatsAppTemplatePreview} as its payload: the template as the provider approved it,
 * filled with the sample values, and a check of the binding's variables against its
 * placeholders; and the sample model of a binding without one lists its variable keys. Without
 * a source the catalog behaves as in 1.6.0.
 *
 * @since 1.6.0
 */
@Slf4j
public class WhatsAppTemplateCatalog implements TemplateCatalog {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String INDEX = "index";

    private final WhatsAppTemplateRegistry registry;
    private final WhatsAppTemplateDefinitionSource definitions;

    /**
     * @param registry the registry whose {@link WhatsAppTemplateRegistry#tenants} and
     *                 {@link WhatsAppTemplateRegistry#listOwn} are shown
     */
    public WhatsAppTemplateCatalog(WhatsAppTemplateRegistry registry) {
        this(registry, null);
    }

    /**
     * @param registry    the registry whose {@link WhatsAppTemplateRegistry#tenants} and
     *                    {@link WhatsAppTemplateRegistry#listOwn} are shown
     * @param definitions reads the approved templates for previews; {@code null} for none
     * @since 1.7.0
     */
    public WhatsAppTemplateCatalog(WhatsAppTemplateRegistry registry, WhatsAppTemplateDefinitionSource definitions) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.definitions = definitions;
    }

    /**
     * The catalog of a registry bean: for a {@link StoreBackedWhatsAppTemplateRegistry}, its
     * fallback, since the admin service reads the store's bindings itself.
     */
    public static WhatsAppTemplateCatalog of(WhatsAppTemplateRegistry registry) {
        return of(registry, null);
    }

    /**
     * {@link #of(WhatsAppTemplateRegistry)} with a definition source for previews.
     *
     * @param registry    the registry bean
     * @param definitions reads the approved templates; {@code null} for none
     * @return the catalog
     * @since 1.7.0
     */
    public static WhatsAppTemplateCatalog of(WhatsAppTemplateRegistry registry,
                                             WhatsAppTemplateDefinitionSource definitions) {
        return new WhatsAppTemplateCatalog(registry instanceof StoreBackedWhatsAppTemplateRegistry storeBacked
                ? storeBacked.fallback() : registry, definitions);
    }

    /** @return the definition source, if there is one */
    public Optional<WhatsAppTemplateDefinitionSource> definitions() {
        return Optional.ofNullable(definitions);
    }

    @Override
    public String channel() {
        return StoreBackedWhatsAppTemplateRegistry.CHANNEL;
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
     * With a definition source: the binding in {@code content} previewed against its approved
     * template, for {@code key}'s tenant. Empty without a source or when {@code content} is not
     * a binding.
     */
    @Override
    public Optional<Object> preview(TemplateKey key, String content, Map<String, Object> model) {
        return lookup(key, content, model, false);
    }

    /** {@link #preview} after fetching the approved template again. */
    @Override
    public Optional<Object> refresh(TemplateKey key, String content, Map<String, Object> model) {
        return lookup(key, content, model, true);
    }

    /**
     * With a definition source: the binding's variable keys (header, body, then buttons) with
     * empty values, so an editor sees which sample values to fill in. Empty without a source.
     */
    @Override
    public Map<String, Object> sampleModel(String content) {
        if (definitions == null) {
            return Map.of();
        }
        return parseQuietly(content).map(WhatsAppTemplateCatalog::variableKeys).orElse(Map.of());
    }

    private Optional<Object> lookup(TemplateKey key, String content, Map<String, Object> model, boolean refresh) {
        if (definitions == null) {
            return Optional.empty();
        }
        Optional<WhatsAppTemplateBinding> binding = parseQuietly(content);
        if (binding.isEmpty()) {
            return Optional.empty();
        }
        String tenant = key.tenantId();
        String name = binding.get().name();
        String language = binding.get().language();
        WhatsAppTemplateLookup lookup;
        try {
            lookup = refresh ? definitions.refresh(tenant, name, language) : definitions.find(tenant, name, language);
        } catch (RuntimeException e) {
            // The source must not throw; one that does must not break the admin API either. Only the
            // exception class is logged: a message could carry a credential.
            log.warn("WhatsApp template definition source failed: {}", e.getClass().getName());
            lookup = WhatsAppTemplateLookup.unavailable("The template definition could not be read ("
                    + e.getClass().getSimpleName() + ")");
        }
        if (lookup == null) {
            lookup = WhatsAppTemplateLookup.unavailable("The template definition source returned nothing");
        }
        return Optional.of(WhatsAppTemplatePreview.of(binding.get(), lookup, model));
    }

    private static Optional<WhatsAppTemplateBinding> parseQuietly(String content) {
        if (content == null || content.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(fromJson(content));
        } catch (IllegalArgumentException _) {
            return Optional.empty();
        }
    }

    private static Map<String, Object> variableKeys(WhatsAppTemplateBinding binding) {
        Map<String, Object> model = new LinkedHashMap<>();
        binding.header().forEach(variable -> model.putIfAbsent(variable, ""));
        binding.body().forEach(variable -> model.putIfAbsent(variable, ""));
        binding.buttons().forEach(button -> model.putIfAbsent(button.variable(), ""));
        return Collections.unmodifiableMap(model);
    }

    /**
     * Read a binding from JSON in the shape documented on this class, as the template store
     * holds it; {@code sub-type} and {@code sub_type} are read as {@code subType}, and an absent
     * list is empty.
     *
     * @param content the JSON
     * @return the binding
     * @throws IllegalArgumentException when the content is not JSON, not an object, or a required
     *                                  value is missing
     * @since 1.7.0
     */
    public static WhatsAppTemplateBinding fromJson(String content) {
        JsonNode node;
        try {
            node = JSON.readTree(content);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("a binding must be JSON: " + e.getOriginalMessage(), e);
        }
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("a binding must be a JSON object");
        }
        JsonNode buttonNodes = node.path("buttons");
        if (!buttonNodes.isMissingNode() && !buttonNodes.isNull() && !buttonNodes.isArray()) {
            throw new IllegalArgumentException("buttons must be an array");
        }
        List<WhatsAppTemplateBinding.Button> buttons = new ArrayList<>();
        for (JsonNode button : buttonNodes) {
            if (!button.hasNonNull(INDEX)) {
                throw new IllegalArgumentException("button index is required");
            }
            buttons.add(new WhatsAppTemplateBinding.Button(button.get(INDEX).asInt(),
                    text(button, "subType", "sub-type", "sub_type"), text(button, "variable")));
        }
        return new WhatsAppTemplateBinding(text(node, "name"), text(node, "language"), strings(node, "header"),
                strings(node, "body"), buttons);
    }

    private static String text(JsonNode node, String... names) {
        for (String name : names) {
            if (node.hasNonNull(name)) {
                return node.get(name).asText();
            }
        }
        return null;
    }

    /** A list of variable names; absent or {@code null} is empty, anything but an array is refused. */
    private static List<String> strings(JsonNode node, String field) {
        JsonNode array = node.path(field);
        if (array.isMissingNode() || array.isNull()) {
            return List.of();
        }
        if (!array.isArray()) {
            throw new IllegalArgumentException(field + " must be an array of variable names");
        }
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(value.isNull() ? null : value.asText()));
        return values;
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
                    .put(INDEX, button.index())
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
