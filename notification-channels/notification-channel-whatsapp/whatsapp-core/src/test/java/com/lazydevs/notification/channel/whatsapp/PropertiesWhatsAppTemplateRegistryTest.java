package com.lazydevs.notification.channel.whatsapp;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PropertiesWhatsAppTemplateRegistryTest {

    static WhatsAppProperties.Template template(String name, String language, List<String> body) {
        WhatsAppProperties.Template template = new WhatsAppProperties.Template();
        template.setName(name);
        template.setLanguage(language);
        template.setBody(new ArrayList<>(body));
        return template;
    }

    static WhatsAppProperties.Button button(Integer index, String subType, String variable) {
        WhatsAppProperties.Button button = new WhatsAppProperties.Button();
        button.setIndex(index);
        button.setSubType(subType);
        button.setVariable(variable);
        return button;
    }

    private static WhatsAppProperties properties(String tenant, String id, WhatsAppProperties.Template template) {
        WhatsAppProperties properties = new WhatsAppProperties();
        Map<String, WhatsAppProperties.Template> byId = new LinkedHashMap<>();
        byId.put(id, template);
        properties.getTemplates().put(tenant, byId);
        return properties;
    }

    @Test
    void tenantEntryWins_thenDefaultTenant_thenNothing() {
        WhatsAppProperties properties = properties("default", "order-shipped",
                template("order_shipped", "en", List.of("customerName")));
        properties.getTemplates().put("acme", new LinkedHashMap<>(Map.of("order-shipped",
                template("acme_order_shipped", "en_US", List.of("customerName", "orderNumber")))));
        PropertiesWhatsAppTemplateRegistry registry = new PropertiesWhatsAppTemplateRegistry(properties);

        assertThat(registry.find("acme", "order-shipped")).get()
                .extracting(WhatsAppTemplateBinding::name).isEqualTo("acme_order_shipped");
        assertThat(registry.find("globex", "order-shipped")).get()
                .extracting(WhatsAppTemplateBinding::name).isEqualTo("order_shipped");
        assertThat(registry.find(null, "order-shipped")).isPresent();
        assertThat(registry.find("acme", "unknown")).isEmpty();
        assertThat(registry.find("acme", null)).isEmpty();
        assertThat(registry.bindings()).containsOnlyKeys("default", "acme");
    }

    @Test
    void listing_tenantOwnOverDefault_matchingFind() {
        WhatsAppProperties properties = properties("default", "order-shipped",
                template("order_shipped", "en", List.of("customerName")));
        properties.getTemplates().get("default").put("welcome", template("welcome", "en", List.of()));
        properties.getTemplates().put("acme", new LinkedHashMap<>(Map.of("order-shipped",
                template("acme_order_shipped", "en_US", List.of("customerName", "orderNumber")))));
        properties.getTemplates().put("empty", new LinkedHashMap<>());
        PropertiesWhatsAppTemplateRegistry registry = new PropertiesWhatsAppTemplateRegistry(properties);

        assertThat(registry.tenants()).as("default and tenants without entries are not listed")
                .containsExactly("acme");
        assertThat(registry.listOwn("acme")).containsOnlyKeys("order-shipped");
        assertThat(registry.listOwn(null)).containsOnlyKeys("order-shipped", "welcome");
        assertThat(registry.listOwn("default")).isEqualTo(registry.listOwn(null));
        assertThat(registry.listOwn("globex")).isEmpty();

        Map<String, WhatsAppTemplateBinding> acme = registry.list("acme");
        assertThat(acme.keySet()).containsExactly("order-shipped", "welcome");
        assertThat(acme.get("order-shipped").name()).isEqualTo("acme_order_shipped");
        assertThat(acme.get("welcome").name()).as("default fallback").isEqualTo("welcome");
        assertThat(registry.list("globex").get("order-shipped").name()).isEqualTo("order_shipped");
        assertThat(registry.list(null)).isEqualTo(registry.listOwn(null));
        for (String tenant : java.util.Arrays.asList("acme", "globex", null)) {
            registry.list(tenant).forEach((id, binding) ->
                    assertThat(registry.find(tenant, id)).contains(binding));
        }
    }

    @Test
    void listing_treatsABlankTenantAsFindDoes() {
        WhatsAppProperties properties = properties("default", "order", template("default_order", "en", List.of()));
        properties.getTemplates().put(" ", new LinkedHashMap<>(Map.of("order", template("blank_order", "en", List.of()))));
        PropertiesWhatsAppTemplateRegistry registry = new PropertiesWhatsAppTemplateRegistry(properties);

        assertThat(registry.find(" ", "order")).get().extracting(WhatsAppTemplateBinding::name).isEqualTo("blank_order");
        assertThat(registry.list(" ").get("order").name()).isEqualTo("blank_order");
        assertThat(registry.listOwn(" ")).containsOnlyKeys("order");
        assertThat(WhatsAppTemplateRegistry.isDefaultTenant(" ")).isFalse();
        assertThat(WhatsAppTemplateRegistry.isDefaultTenant("default")).isTrue();
        assertThat(WhatsAppTemplateRegistry.isDefaultTenant(null)).isTrue();
    }

    @Test
    void listing_withoutTemplates_isEmpty() {
        PropertiesWhatsAppTemplateRegistry registry = new PropertiesWhatsAppTemplateRegistry(new WhatsAppProperties());

        assertThat(registry.tenants()).isEmpty();
        assertThat(registry.list("acme")).isEmpty();
        assertThat(registry.listOwn(null)).isEmpty();
    }

    @Test
    void listing_defaultsOfAFindOnlyRegistry_areEmpty() {
        WhatsAppTemplateBinding binding = new WhatsAppTemplateBinding("x", "en", null, null, null);
        WhatsAppTemplateRegistry findOnly = (tenant, id) -> java.util.Optional.of(binding);

        assertThat(findOnly.tenants()).isEmpty();
        assertThat(findOnly.listOwn("acme")).isEmpty();
        assertThat(findOnly.list("acme")).isEmpty();
    }

    @Test
    void buildsButtons_normalisingTheSubType() {
        WhatsAppProperties.Template template = template("order_shipped", "en", List.of());
        template.getButtons().add(button(0, "Quick-Reply", "trackingToken"));
        WhatsAppTemplateBinding binding = new PropertiesWhatsAppTemplateRegistry(
                properties("default", "order-shipped", template)).find("x", "order-shipped").orElseThrow();

        assertThat(binding.buttons()).containsExactly(
                new WhatsAppTemplateBinding.Button(0, "quick_reply", "trackingToken"));
        assertThat(binding.header()).isEmpty();
    }

    @Test
    void incompleteBindings_failConstruction_namingTheProperty() {
        WhatsAppProperties noName = properties("acme", "order-shipped", template(null, "en", List.of()));
        assertThatThrownBy(() -> new PropertiesWhatsAppTemplateRegistry(noName))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("notification.whatsapp.templates.acme.order-shipped")
                .hasMessageContaining("name");
        WhatsAppProperties blankLanguage = properties("acme", "x", template("x", " ", List.of()));
        assertThatThrownBy(() -> new PropertiesWhatsAppTemplateRegistry(blankLanguage))
                .hasMessageContaining("language");
        WhatsAppProperties blankVariable = properties("acme", "x", template("x", "en", List.of("ok", " ")));
        assertThatThrownBy(() -> new PropertiesWhatsAppTemplateRegistry(blankVariable))
                .hasMessageContaining("body variable 2");
        WhatsAppProperties.Template badButton = template("x", "en", List.of());
        badButton.getButtons().add(button(10, "url", "v"));
        WhatsAppProperties badButtonProperties = properties("acme", "x", badButton);
        assertThatThrownBy(() -> new PropertiesWhatsAppTemplateRegistry(badButtonProperties))
                .hasMessageContaining("button index");
        WhatsAppProperties.Template noIndex = template("x", "en", List.of());
        noIndex.getButtons().add(button(null, "url", "v"));
        WhatsAppProperties noIndexProperties = properties("acme", "x", noIndex);
        assertThatThrownBy(() -> new PropertiesWhatsAppTemplateRegistry(noIndexProperties))
                .hasMessageContaining("button index is required");
        WhatsAppProperties emptyEntry = properties("acme", "x", null);
        assertThatThrownBy(() -> new PropertiesWhatsAppTemplateRegistry(emptyEntry))
                .hasMessageContaining("is empty");
    }

    @Test
    void emptyProperties_findNothing() {
        assertThat(new PropertiesWhatsAppTemplateRegistry(new WhatsAppProperties()).find("a", "b")).isEmpty();
        assertThat(new PropertiesWhatsAppTemplateRegistry(null).bindings()).isEmpty();
    }
}
