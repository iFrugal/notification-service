package com.lazydevs.notification.channel.whatsapp;

import com.lazydevs.notification.api.template.TemplateApprovalStatus;
import com.lazydevs.notification.api.template.TemplateKey;
import com.lazydevs.notification.api.template.TemplateStore;
import com.lazydevs.notification.api.template.TemplateVersion;
import com.lazydevs.notification.core.template.store.InMemoryTemplateStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DD-38: bindings published in the template store win over the YAML ones per level, are
 * only returned while sendable, and are cached until the change feed says otherwise.
 */
class StoreBackedWhatsAppTemplateRegistryTest {

    private static final String BINDING = """
            {"name": "%s", "language": "en", "body": ["customerName"],
             "buttons": [{"index": 0, "subType": "url", "variable": "token"}]}""";

    private final InMemoryTemplateStore memory = new InMemoryTemplateStore(10_000);
    private final AtomicInteger lookups = new AtomicInteger();
    private StoreBackedWhatsAppTemplateRegistry registry;

    @BeforeEach
    void setUp() {
        WhatsAppProperties properties = new WhatsAppProperties();
        properties.getTemplates().put("default", Map.of("ORDER", template("yaml_default"),
                "YAML_ONLY", template("yaml_only")));
        properties.getTemplates().put("acme", Map.of("ORDER", template("yaml_acme")));
        properties.getTemplates().put("acme corp", Map.of("ORDER", template("yaml_acme_corp")));
        TemplateStore counting = (TemplateStore) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{TemplateStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("findPublished")) {
                        lookups.incrementAndGet();
                    }
                    return method.invoke(memory, args);
                });
        registry = new StoreBackedWhatsAppTemplateRegistry(counting, new PropertiesWhatsAppTemplateRegistry(properties),
                Duration.ofHours(1), 100);
    }

    private static WhatsAppProperties.Template template(String name) {
        WhatsAppProperties.Template template = new WhatsAppProperties.Template();
        template.setName(name);
        template.setLanguage("en");
        return template;
    }

    private void publish(String tenant, String id, String content) {
        TemplateKey key = TemplateKey.of(tenant, "whatsapp", id);
        long revision = memory.findDraft(key).map(TemplateVersion::revision).orElse(0L);
        TemplateVersion draft = memory.saveDraft(key, TemplateVersion.JSON, content, null, revision, "ann", null);
        memory.publish(key, draft.revision(), "ann", "n");
        registry.templateChanged(key);
    }

    private Optional<String> name(String tenant, String id) {
        return registry.find(tenant, id).map(WhatsAppTemplateBinding::name);
    }

    @Test
    void layersStoreOverYamlTenantThenDefault() {
        assertThat(name("acme", "ORDER")).contains("yaml_acme");
        assertThat(name("globex", "ORDER")).contains("yaml_default");

        publish(null, "ORDER", BINDING.formatted("store_default"));
        assertThat(name("acme", "ORDER")).as("tenant YAML beats default store").contains("yaml_acme");
        assertThat(name("globex", "ORDER")).contains("store_default");
        assertThat(name(null, "ORDER")).contains("store_default");

        publish("acme", "ORDER", BINDING.formatted("store_acme"));
        assertThat(name("acme", "ORDER")).contains("store_acme");
        assertThat(name("acme", "YAML_ONLY")).contains("yaml_only");
        assertThat(name("acme", "NONE")).isEmpty();
        assertThat(registry.find("acme", null)).isEmpty();
    }

    @Test
    void parsesTheFullBinding() {
        publish(null, "ORDER", BINDING.formatted("order_shipped"));

        WhatsAppTemplateBinding binding = registry.find("x", "ORDER").orElseThrow();

        assertThat(binding.language()).isEqualTo("en");
        assertThat(binding.header()).isEmpty();
        assertThat(binding.body()).containsExactly("customerName");
        assertThat(binding.buttons()).containsExactly(new WhatsAppTemplateBinding.Button(0, "url", "token"));
    }

    @Test
    void onlySendableBindingsAreReturnedAndNeverReplacedByYaml() {
        publish(null, "ORDER", BINDING.formatted("store_default"));
        TemplateKey key = TemplateKey.of(null, "whatsapp", "ORDER");

        for (TemplateApprovalStatus status : List.of(TemplateApprovalStatus.SUBMITTED, TemplateApprovalStatus.REJECTED,
                TemplateApprovalStatus.PAUSED, TemplateApprovalStatus.DISABLED, TemplateApprovalStatus.NOT_SUBMITTED)) {
            memory.updateApproval(key, 1, status, null, null, "sys");
            registry.templateChanged(key);
            assertThat(name("globex", "ORDER")).as(status.name()).isEmpty();
        }
        memory.updateApproval(key, 1, TemplateApprovalStatus.APPROVED, null, null, "sys");
        registry.templateChanged(key);
        assertThat(name("globex", "ORDER")).contains("store_default");
    }

    @Test
    void invalidStoredBindingIsNotSendable() {
        publish(null, "ORDER", "{\"name\": \"x\"}");
        assertThat(name("globex", "ORDER")).isEmpty();
        publish(null, "ORDER", "not json");
        assertThat(name("globex", "ORDER")).isEmpty();
        publish(null, "ORDER", "{\"name\":\"x\",\"language\":\"en\",\"buttons\":[{\"subType\":\"url\"}]}");
        assertThat(name("globex", "ORDER")).isEmpty();
        for (String notAnArray : List.of("\"body\": \"customerName\"", "\"header\": {}", "\"buttons\": 1")) {
            publish(null, "ORDER", "{\"name\":\"x\",\"language\":\"en\"," + notAnArray + "}");
            assertThat(name("globex", "ORDER")).as(notAnArray).isEmpty();
        }
        publish(null, "ORDER", "{\"name\":\"x\",\"language\":\"en\",\"body\":null}");
        assertThat(name("globex", "ORDER")).as("null is an empty list").contains("x");
    }

    @Test
    void lookupsAreCachedUntilTheFeedEvicts() {
        // One find looks up the tenant key, then the default key
        name("globex", "ORDER");
        name("globex", "ORDER");
        assertThat(lookups.get()).isEqualTo(2);

        registry.templateChanged(TemplateKey.of(null, "email", "ORDER"));
        name("globex", "ORDER");
        assertThat(lookups.get()).as("other channels do not evict").isEqualTo(2);

        registry.templateChanged(TemplateKey.of(null, "whatsapp", "ORDER"));
        name("globex", "ORDER");
        assertThat(lookups.get()).as("only the default key is looked up again").isEqualTo(3);

        registry.allTemplatesChanged();
        name("globex", "ORDER");
        assertThat(lookups.get()).isEqualTo(5);
    }

    @Test
    void aTenantThatCannotBeAStoreKeyStillGetsItsYamlBinding() {
        publish(null, "ORDER", BINDING.formatted("store_default"));

        assertThat(name("acme corp", "ORDER")).contains("yaml_acme_corp");
        assertThat(name("other corp", "ORDER")).contains("store_default");
    }

    @Test
    void idsThatCannotBeStoreKeysGoStraightToTheFallback() {
        assertThat(name("acme", "not a key")).isEmpty();
        assertThat(lookups.get()).isZero();
    }

    private Map<String, String> names(Map<String, WhatsAppTemplateBinding> bindings) {
        Map<String, String> names = new java.util.TreeMap<>();
        bindings.forEach((id, binding) -> names.put(id, binding.name()));
        return names;
    }

    private void assertListMatchesFind(String tenant) {
        Map<String, WhatsAppTemplateBinding> listed = registry.list(tenant);
        for (String id : List.of("ORDER", "YAML_ONLY", "STORE_ONLY", "ACME_ONLY", "NONE")) {
            assertThat(Optional.ofNullable(listed.get(id))).as(tenant + "/" + id).isEqualTo(registry.find(tenant, id));
        }
    }

    @Test
    void listing_mergesStoreOverYamlPerLevel() {
        assertThat(names(registry.list("globex"))).containsExactly(
                Map.entry("ORDER", "yaml_default"), Map.entry("YAML_ONLY", "yaml_only"));
        assertThat(registry.tenants()).containsExactly("acme", "acme corp");

        publish(null, "ORDER", BINDING.formatted("store_default"));
        publish(null, "STORE_ONLY", BINDING.formatted("store_only"));
        publish("acme", "ACME_ONLY", BINDING.formatted("store_acme_only"));
        publish("initech", "ORDER", BINDING.formatted("store_initech"));

        assertThat(names(registry.list("acme"))).containsExactly(
                Map.entry("ACME_ONLY", "store_acme_only"), Map.entry("ORDER", "yaml_acme"),
                Map.entry("STORE_ONLY", "store_only"), Map.entry("YAML_ONLY", "yaml_only"));
        assertThat(names(registry.list("globex"))).containsExactly(
                Map.entry("ORDER", "store_default"), Map.entry("STORE_ONLY", "store_only"),
                Map.entry("YAML_ONLY", "yaml_only"));
        assertThat(names(registry.list(null))).isEqualTo(names(registry.list("globex")));
        assertThat(names(registry.list("initech"))).containsEntry("ORDER", "store_initech");
        assertThat(names(registry.list("acme corp"))).containsEntry("ORDER", "yaml_acme_corp");

        assertThat(names(registry.listOwn("acme"))).containsExactly(
                Map.entry("ACME_ONLY", "store_acme_only"), Map.entry("ORDER", "yaml_acme"));
        assertThat(names(registry.listOwn(null))).containsExactly(
                Map.entry("ORDER", "store_default"), Map.entry("STORE_ONLY", "store_only"),
                Map.entry("YAML_ONLY", "yaml_only"));
        assertThat(names(registry.listOwn("acme corp"))).containsExactly(Map.entry("ORDER", "yaml_acme_corp"));
        assertThat(registry.tenants()).containsExactly("acme", "acme corp", "initech");
        for (String tenant : java.util.Arrays.asList("acme", "globex", "initech", "acme corp", null)) {
            assertListMatchesFind(tenant);
        }
    }

    @Test
    void listing_appliesTheSendabilityRuleOfFind() {
        publish(null, "ORDER", BINDING.formatted("store_default"));
        publish("acme", "ORDER", BINDING.formatted("store_acme"));
        publish("initech", "ORDER", BINDING.formatted("store_initech"));
        TemplateKey defaults = TemplateKey.of(null, "whatsapp", "ORDER");
        TemplateKey acme = TemplateKey.of("acme", "whatsapp", "ORDER");
        memory.updateApproval(defaults, 1, TemplateApprovalStatus.REJECTED, null, "bad", "sys");
        memory.updateApproval(acme, 1, TemplateApprovalStatus.PAUSED, null, null, "sys");
        memory.updateApproval(TemplateKey.of("initech", "whatsapp", "ORDER"), 1, TemplateApprovalStatus.SUBMITTED,
                null, null, "sys");
        registry.allTemplatesChanged();

        assertThat(registry.list("globex")).as("a rejected default hides the YAML default").doesNotContainKey("ORDER");
        assertThat(registry.list("acme")).as("a paused tenant binding hides its YAML, not only the store one")
                .doesNotContainKey("ORDER");
        assertThat(registry.listOwn(null)).doesNotContainKey("ORDER").containsKey("YAML_ONLY");
        assertThat(registry.listOwn("acme")).isEmpty();
        assertThat(registry.tenants()).as("a tenant with only unsendable store bindings is not added")
                .containsExactly("acme", "acme corp");
        for (String tenant : java.util.Arrays.asList("acme", "globex", "initech", null)) {
            assertListMatchesFind(tenant);
        }

        memory.updateApproval(defaults, 1, TemplateApprovalStatus.APPROVED, null, null, "sys");
        registry.templateChanged(defaults);
        assertThat(names(registry.list("globex"))).containsEntry("ORDER", "store_default");

        publish(null, "STORE_ONLY", "not json");
        assertThat(registry.list("globex")).as("a binding that does not parse is not listed")
                .doesNotContainKey("STORE_ONLY");
        assertListMatchesFind("globex");
    }

    @Test
    void listing_overACustomFallback() {
        WhatsAppTemplateRegistry findOnly = (tenant, id) -> Optional.empty();
        StoreBackedWhatsAppTemplateRegistry overCustom = new StoreBackedWhatsAppTemplateRegistry(memory, findOnly,
                Duration.ZERO, 0);
        publish(null, "ORDER", BINDING.formatted("store_default"));

        assertThat(overCustom.fallback()).isSameAs(findOnly);
        assertThat(names(overCustom.list("acme"))).containsExactly(Map.entry("ORDER", "store_default"));
        assertThat(names(overCustom.listOwn(null))).containsExactly(Map.entry("ORDER", "store_default"));
        assertThat(overCustom.listOwn("acme")).isEmpty();
        assertThat(overCustom.tenants()).isEmpty();
    }

    @Test
    void listing_tenantsAgreeWithTheCachedBindings() {
        publish("initech", "ORDER", BINDING.formatted("store_initech"));
        assertThat(registry.listOwn("initech")).containsKey("ORDER");

        // The approval changes in the store, but the change feed has not evicted the key yet
        memory.updateApproval(TemplateKey.of("initech", "whatsapp", "ORDER"), 1, TemplateApprovalStatus.PAUSED,
                null, null, "sys");
        assertThat(registry.listOwn("initech")).containsKey("ORDER");
        assertThat(registry.tenants()).contains("initech");

        registry.allTemplatesChanged();
        assertThat(registry.listOwn("initech")).isEmpty();
        assertThat(registry.tenants()).doesNotContain("initech");
    }
}
