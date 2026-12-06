package com.lazydevs.notification.channel.whatsapp;

import com.lazydevs.notification.api.template.TemplateKey;
import com.lazydevs.notification.api.template.TemplateStoreException;
import com.lazydevs.notification.api.template.TemplateVersion;
import com.lazydevs.notification.core.config.NotificationCoreAutoConfiguration;
import com.lazydevs.notification.core.config.NotificationCoreDefaultsAutoConfiguration;
import com.lazydevs.notification.core.config.NotificationTemplateStoreAutoConfiguration;
import com.lazydevs.notification.core.template.admin.TemplateAdminService;
import com.lazydevs.notification.core.template.admin.TemplateCatalog;
import com.lazydevs.notification.core.template.admin.TemplateDetail;
import com.lazydevs.notification.core.template.admin.TemplateLayerSource;
import com.lazydevs.notification.core.template.admin.TemplateListItem;
import com.lazydevs.notification.core.template.store.InMemoryTemplateStore;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * DD-44: WhatsApp bindings as read-only templates of the admin service, in the documented
 * JSON shape, wired only alongside the WhatsApp registry.
 */
class WhatsAppTemplateCatalogTest {

    private static final String FULL_JSON = """
            {
              "name" : "order_shipped",
              "language" : "en_US",
              "header" : [ "customerName" ],
              "body" : [ "customerName", "orderNumber" ],
              "buttons" : [ {
                "index" : 0,
                "subType" : "url",
                "variable" : "trackingToken"
              } ]
            }""";

    private static final String[] YAML = {
            "notification.whatsapp.templates.default.order.name=order_shipped",
            "notification.whatsapp.templates.default.order.language=en",
            "notification.whatsapp.templates.default.order.body[0]=customerName",
            "notification.whatsapp.templates.acme.order.name=acme_order",
            "notification.whatsapp.templates.acme.order.language=en",
    };

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(NotificationCoreAutoConfiguration.class,
                    NotificationCoreDefaultsAutoConfiguration.class, NotificationTemplateStoreAutoConfiguration.class,
                    WhatsAppChannelAutoConfiguration.class));

    @Test
    void toJson_writesTheDocumentedShapeThatTheStoreReads() throws Exception {
        WhatsAppTemplateBinding binding = new WhatsAppTemplateBinding("order_shipped", "en_US",
                List.of("customerName"), List.of("customerName", "orderNumber"),
                List.of(new WhatsAppTemplateBinding.Button(0, "url", "trackingToken")));

        String json = WhatsAppTemplateCatalog.toJson(binding);

        assertThat(json.replace("\r\n", "\n")).isEqualTo(FULL_JSON);
        StoreBackedWhatsAppTemplateRegistry parser = new StoreBackedWhatsAppTemplateRegistry(
                new InMemoryTemplateStore(1024), (tenant, id) -> java.util.Optional.empty(), Duration.ZERO, 0);
        assertThat(parser.parse(json)).as("round trip through the store's reader").isEqualTo(binding);
    }

    @Test
    void toJson_alwaysWritesEveryField() {
        String json = WhatsAppTemplateCatalog.toJson(new WhatsAppTemplateBinding("hello", "en", null, null, null));

        assertThat(json.replace("\r\n", "\n")).isEqualTo("""
                {
                  "name" : "hello",
                  "language" : "en",
                  "header" : [ ],
                  "body" : [ ],
                  "buttons" : [ ]
                }""");
    }

    @Test
    void catalog_showsTheRegistryLayers() {
        WhatsAppProperties properties = new WhatsAppProperties();
        properties.getTemplates().put("default", Map.of("ORDER", template("order_shipped")));
        properties.getTemplates().put("acme", Map.of("ORDER", template("acme_order")));
        TemplateCatalog catalog = new WhatsAppTemplateCatalog(new PropertiesWhatsAppTemplateRegistry(properties));

        assertThat(catalog.channel()).isEqualTo("whatsapp");
        assertThat(catalog.tenants()).containsExactly("acme");
        assertThat(catalog.templates(null)).containsOnlyKeys("ORDER");
        assertThat(catalog.templates(null).get("ORDER")).contains("\"name\" : \"order_shipped\"");
        assertThat(catalog.templates("acme").get("ORDER")).contains("\"name\" : \"acme_order\"");
        assertThat(catalog.templates("globex")).isEmpty();
    }

    @Test
    void of_unwrapsTheStoreBackedRegistry() {
        PropertiesWhatsAppTemplateRegistry yaml = new PropertiesWhatsAppTemplateRegistry(new WhatsAppProperties());
        InMemoryTemplateStore store = new InMemoryTemplateStore(1024);
        TemplateKey key = TemplateKey.of(null, "whatsapp", "STORED");
        TemplateVersion draft = store.saveDraft(key, TemplateVersion.JSON,
                "{\"name\":\"stored\",\"language\":\"en\"}", null, 0, "ann", null);
        store.publish(key, draft.revision(), "ann", "n");
        StoreBackedWhatsAppTemplateRegistry storeBacked = new StoreBackedWhatsAppTemplateRegistry(store, yaml,
                Duration.ZERO, 0);

        assertThat(storeBacked.listOwn(null)).containsOnlyKeys("STORED");
        assertThat(WhatsAppTemplateCatalog.of(storeBacked).templates(null))
                .as("store bindings come from the store, not the catalog").isEmpty();
    }

    @Test
    void autoConfiguration_addsTheBindingsToTheAdminService() {
        runner.withBean(InMemoryTemplateStore.class, () -> new InMemoryTemplateStore(4096))
                .withPropertyValues(YAML)
                .withPropertyValues("notification.template.legacy-helpers=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(WhatsAppTemplateCatalog.class);
                    TemplateAdminService admin = context.getBean(TemplateAdminService.class);

                    List<TemplateListItem> items = admin.list("whatsapp");
                    assertThat(items).singleElement().satisfies(item -> {
                        assertThat(item.templateId()).isEqualTo("order");
                        assertThat(item.builtIn()).isTrue();
                        assertThat(item.builtInTenants()).containsExactly("acme");
                        assertThat(item.editable()).isFalse();
                    });
                    assertThat(admin.tenantOverrides("whatsapp", null)).singleElement()
                            .satisfies(s -> assertThat(s.key()).isEqualTo(TemplateKey.of("acme", "whatsapp", "order")));

                    TemplateDetail globex = admin.get(TemplateKey.of("globex", "whatsapp", "order"));
                    assertThat(globex.effectiveSource()).isEqualTo(TemplateLayerSource.DEFAULT_BUILT_IN);
                    assertThat(globex.inheritedContent()).contains("\"body\" : [ \"customerName\" ]");
                    assertThat(admin.preview(globex.key(), globex.inheritedContent(), null).text())
                            .isEqualTo(globex.inheritedContent());
                    assertThat(admin.preview(globex.key(), globex.inheritedContent(), null).payload())
                            .as("no definition source: the 1.6.0 preview, without payload").isNull();
                    assertThat(globex.sampleModel()).as("no definition source: no seeded sample model").isEmpty();

                    TemplateStoreException refused = catchThrowableOfType(TemplateStoreException.class,
                            () -> admin.saveDraft(globex.key(), "{}", null, 0, "ann", null));
                    assertThat(refused.getReason()).isEqualTo(TemplateStoreException.Reason.READ_ONLY_CHANNEL);
                });
    }

    @Test
    void autoConfiguration_userCatalogReplacesTheDefault() {
        runner.withBean(InMemoryTemplateStore.class, () -> new InMemoryTemplateStore(4096))
                .withBean(WhatsAppTemplateCatalog.class,
                        () -> new WhatsAppTemplateCatalog((tenant, id) -> java.util.Optional.empty()))
                .withPropertyValues(YAML)
                .withPropertyValues("notification.template.legacy-helpers=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(WhatsAppTemplateCatalog.class);
                    assertThat(context.getBean(TemplateAdminService.class).list("whatsapp")).isEmpty();
                });
    }

    private static WhatsAppProperties.Template template(String name) {
        WhatsAppProperties.Template template = new WhatsAppProperties.Template();
        template.setName(name);
        template.setLanguage("en");
        return template;
    }
}
