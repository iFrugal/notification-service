package com.lazydevs.notification.core.template.admin;

import com.lazydevs.notification.api.template.TemplateKey;
import com.lazydevs.notification.api.template.TemplateStoreException;
import com.lazydevs.notification.api.template.TemplateStoreException.Reason;
import com.lazydevs.notification.api.template.TemplateSummary;
import com.lazydevs.notification.api.template.TemplateVersion;
import com.lazydevs.notification.core.config.NotificationProperties;
import com.lazydevs.notification.core.template.NotificationTemplateEngine;
import com.lazydevs.notification.core.template.ResourceLoaderTemplateSource;
import com.lazydevs.notification.core.template.store.InMemoryTemplateStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * DD-44: read-only catalog templates (WhatsApp bindings) in the admin service, shown like
 * built-in files, and no change at all without a catalog.
 */
class TemplateAdminServiceCatalogTest {

    private static final String ORDER = "{\n  \"name\" : \"order_shipped\",\n  \"language\" : \"en\"\n}";
    private static final String ACME_ORDER = "{\n  \"name\" : \"acme_order\",\n  \"language\" : \"en\"\n}";
    private static final String WELCOME = "{\n  \"name\" : \"welcome\",\n  \"language\" : \"en\"\n}";
    private static final TemplateKey DEFAULT_ORDER = TemplateKey.of(null, "whatsapp", "ORDER");
    private static final TemplateKey ACME_ORDER_KEY = TemplateKey.of("acme", "whatsapp", "ORDER");
    private static final TemplateKey GLOBEX_ORDER = TemplateKey.of("globex", "whatsapp", "ORDER");

    @TempDir
    Path dir;

    private final NotificationProperties properties = new NotificationProperties();
    private InMemoryTemplateStore store;
    private NotificationTemplateEngine engine;
    private ResourceLoaderTemplateSource source;
    private TemplateAdminService plain;
    private TemplateAdminService withCatalog;

    /** A catalog over fixed maps, as a channel module would contribute one. */
    record FixedCatalog(String channel, Map<String, Map<String, String>> byTenant) implements TemplateCatalog {

        @Override
        public Set<String> tenants() {
            return byTenant.keySet().stream().filter(t -> !t.equals("default"))
                    .collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new));
        }

        @Override
        public Map<String, String> templates(String tenantId) {
            return byTenant.getOrDefault(tenantId == null ? "default" : tenantId, Map.of());
        }
    }

    static FixedCatalog whatsapp() {
        Map<String, Map<String, String>> byTenant = new LinkedHashMap<>();
        byTenant.put("default", Map.of("ORDER", ORDER, "WELCOME", WELCOME, "not a key", ORDER));
        byTenant.put("acme", Map.of("ORDER", ACME_ORDER));
        byTenant.put("acme corp", Map.of("ORDER", ACME_ORDER));
        return new FixedCatalog("WhatsApp", byTenant);
    }

    @BeforeEach
    void setUp() throws IOException {
        properties.getTemplate().setBasePath(dir.toUri().toString());
        properties.getTemplate().setLegacyHelpers(false);
        write("default/email/WELCOME.ftl", "[SUBJECT]Hi[/SUBJECT]Body");
        write("globex/email/WELCOME.ftl", "[SUBJECT]Globex[/SUBJECT]hi");
        write("default/sms/OTP.ftl", "Code ${code}");
        // A FreeMarker fallback for WhatsApp: shown only where the catalog has no binding
        write("default/whatsapp/FALLBACK.ftl", "Plain ${x}");
        write("default/whatsapp/WELCOME.ftl", "shadowed by the binding");
        store = new InMemoryTemplateStore(4096);
        source = new ResourceLoaderTemplateSource(new DefaultResourceLoader(), properties);
        engine = new NotificationTemplateEngine(properties, source, store);
        plain = service(new TemplateAdminService.Options(TemplateAdminService.DEFAULT_EDITABLE_CHANNELS, 4096, 50));
        withCatalog = service(new TemplateAdminService.Options(TemplateAdminService.DEFAULT_EDITABLE_CHANNELS, 4096,
                50, List.of(), List.of(whatsapp())));
    }

    private TemplateAdminService service(TemplateAdminService.Options options) {
        return new TemplateAdminService(engine, source, store, options, TemplateSampleProvider.NONE, key -> { });
    }

    private void write(String path, String content) throws IOException {
        Path file = dir.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private void storeOverride(TemplateKey key, String content) {
        TemplateVersion draft = store.saveDraft(key, TemplateVersion.JSON, content, null, 0, "ann", null);
        store.publish(key, draft.revision(), "ann", "n");
    }

    @Test
    void listShowsCatalogEntriesAsReadOnlyBuiltIns() {
        storeOverride(TemplateKey.of(null, "whatsapp", "STORED"), ORDER);

        List<TemplateListItem> items = withCatalog.list("whatsapp");

        assertThat(items).extracting(TemplateListItem::templateId)
                .as("ids and tenants that cannot be keys are skipped").containsExactly("FALLBACK", "ORDER", "STORED",
                        "WELCOME");
        TemplateListItem order = items.get(1);
        assertThat(order.channel()).isEqualTo("whatsapp");
        assertThat(order.builtIn()).isTrue();
        assertThat(order.builtInTenants()).containsExactly("acme");
        assertThat(order.defaultOverride()).isNull();
        assertThat(order.editable()).isFalse();
        TemplateListItem stored = items.get(2);
        assertThat(stored.builtIn()).isFalse();
        assertThat(stored.defaultOverride().version()).isEqualTo(1);
        assertThat(withCatalog.list(null)).extracting(i -> i.channel() + "/" + i.templateId()).containsExactly(
                "email/WELCOME", "sms/OTP", "whatsapp/FALLBACK", "whatsapp/ORDER", "whatsapp/STORED",
                "whatsapp/WELCOME");
        assertThat(withCatalog.list("email")).isEqualTo(plain.list("email"));
    }

    @Test
    void tenantOverridesIncludeCatalogTenantEntriesOnce() {
        storeOverride(TemplateKey.of("initech", "whatsapp", "ORDER"), ORDER);

        List<TemplateSummary> overrides = withCatalog.tenantOverrides("whatsapp", null);

        assertThat(overrides).extracting(s -> s.key().tenantId()).containsExactly("acme", "initech");
        assertThat(overrides.get(0).key()).isEqualTo(ACME_ORDER_KEY);
        assertThat(overrides.get(0).published()).isNull();
        assertThat(overrides.get(0).draft()).isNull();
        assertThat(overrides.get(1).published().version()).isEqualTo(1);
        assertThat(withCatalog.tenantOverrides(null, "WELCOME")).isEmpty();
        assertThat(withCatalog.tenantOverrides("email", null)).isEqualTo(plain.tenantOverrides("email", null));

        storeOverride(ACME_ORDER_KEY, ORDER);
        assertThat(withCatalog.tenantOverrides("whatsapp", "ORDER"))
                .as("a store entry for the same key is listed instead of the catalog entry")
                .extracting(s -> s.published() == null).containsExactly(false, false);
    }

    @Test
    void getReturnsTheBindingAsTheLayersBuiltInContent() {
        TemplateDetail defaults = withCatalog.get(DEFAULT_ORDER);
        assertThat(defaults.contentType()).isEqualTo(TemplateVersion.JSON);
        assertThat(defaults.editable()).isFalse();
        assertThat(defaults.effectiveSource()).isEqualTo(TemplateLayerSource.DEFAULT_BUILT_IN);
        assertThat(defaults.builtInContent()).isEqualTo(ORDER);
        assertThat(defaults.inheritedContent()).isEqualTo(ORDER);

        TemplateDetail acme = withCatalog.get(ACME_ORDER_KEY);
        assertThat(acme.effectiveSource()).isEqualTo(TemplateLayerSource.TENANT_BUILT_IN);
        assertThat(acme.builtInContent()).isEqualTo(ACME_ORDER);

        TemplateDetail globex = withCatalog.get(GLOBEX_ORDER);
        assertThat(globex.effectiveSource()).isEqualTo(TemplateLayerSource.DEFAULT_BUILT_IN);
        assertThat(globex.builtInContent()).isNull();
        assertThat(globex.inheritedContent()).isEqualTo(ORDER);

        assertThat(withCatalog.get(TemplateKey.of(null, "whatsapp", "WELCOME")).builtInContent())
                .as("the binding shadows a FreeMarker file of the same id").isEqualTo(WELCOME);
        assertThat(withCatalog.get(TemplateKey.of(null, "whatsapp", "FALLBACK")).builtInContent())
                .isEqualTo("Plain ${x}");

        storeOverride(DEFAULT_ORDER, WELCOME);
        TemplateDetail overridden = withCatalog.get(GLOBEX_ORDER);
        assertThat(overridden.effectiveSource()).isEqualTo(TemplateLayerSource.DEFAULT_OVERRIDE);
        assertThat(withCatalog.get(DEFAULT_ORDER).builtInContent()).as("drift stays visible").isEqualTo(ORDER);

        TemplateStoreException missing = catchThrowableOfType(TemplateStoreException.class,
                () -> withCatalog.get(TemplateKey.of(null, "whatsapp", "NOPE")));
        assertThat(missing.getReason()).isEqualTo(Reason.NOT_FOUND);
    }

    @Test
    void previewReturnsTheBindingJsonAndValidateIsOk() {
        String content = withCatalog.get(ACME_ORDER_KEY).builtInContent();

        TemplateCheckResult preview = withCatalog.preview(ACME_ORDER_KEY, content, Map.of("ignored", 1));
        assertThat(preview.ok()).isTrue();
        assertThat(preview.text()).isEqualTo(content);
        assertThat(preview.subject()).isNull();
        assertThat(preview.html()).isNull();
        assertThat(withCatalog.validate(ACME_ORDER_KEY, content, null).ok()).isTrue();
    }

    @Test
    void writesToCatalogEntriesAreRefusedAsReadOnly() {
        for (TemplateKey key : List.of(DEFAULT_ORDER, ACME_ORDER_KEY)) {
            for (Runnable write : List.<Runnable>of(
                    () -> withCatalog.saveDraft(key, ORDER, null, 0, "ann", null),
                    () -> withCatalog.publish(key, 1, "ann", "n"),
                    () -> withCatalog.restore(key, 1, "ann", "n"),
                    () -> withCatalog.discard(key, "ann", "n"),
                    () -> withCatalog.reset(key, "ann", "n"))) {
                TemplateStoreException e = catchThrowableOfType(TemplateStoreException.class, write::run);
                assertThat(e.getReason()).isEqualTo(Reason.READ_ONLY_CHANNEL);
            }
        }
        assertThat(store.summaries(com.lazydevs.notification.api.template.TemplateFilter.all())).isEmpty();
    }

    @Test
    void anEditableWhatsAppChannelStillTakesStoreOverridesOverTheCatalog() {
        TemplateAdminService editable = service(new TemplateAdminService.Options(Set.of("email", "whatsapp"), 4096, 50,
                List.of(), List.of(whatsapp())));

        TemplateVersion draft = editable.saveDraft(DEFAULT_ORDER, WELCOME, null, 0, "ann", null);
        editable.publish(DEFAULT_ORDER, draft.revision(), "ann", "n");

        TemplateDetail detail = editable.get(DEFAULT_ORDER);
        assertThat(detail.editable()).isTrue();
        assertThat(detail.effectiveSource()).isEqualTo(TemplateLayerSource.DEFAULT_OVERRIDE);
        assertThat(detail.published().content()).isEqualTo(WELCOME);
        assertThat(detail.builtInContent()).isEqualTo(ORDER);
    }

    @Test
    void withoutACatalogWhatsAppShowsOnlyStoreEntriesAndFilesAsBefore() {
        assertThat(plain.list("whatsapp")).extracting(TemplateListItem::templateId)
                .containsExactly("FALLBACK", "WELCOME");
        assertThat(plain.tenantOverrides("whatsapp", null)).isEmpty();
        assertThat(plain.get(TemplateKey.of(null, "whatsapp", "WELCOME")).builtInContent())
                .isEqualTo("shadowed by the binding");
        TemplateStoreException missing = catchThrowableOfType(TemplateStoreException.class,
                () -> plain.get(DEFAULT_ORDER));
        assertThat(missing.getReason()).isEqualTo(Reason.NOT_FOUND);

        TemplateAdminService emptyCatalogs = service(new TemplateAdminService.Options(
                TemplateAdminService.DEFAULT_EDITABLE_CHANNELS, 4096, 50, null, null));
        assertThat(emptyCatalogs.list(null)).isEqualTo(plain.list(null));
        assertThat(emptyCatalogs.tenantOverrides(null, null)).isEqualTo(plain.tenantOverrides(null, null));
    }

    @Test
    void optionsRefuseTwoCatalogsForOneChannel() {
        List<TemplateCatalog> twoForWhatsApp = List.of(whatsapp(), new FixedCatalog("whatsapp", Map.of()));
        assertThatThrownBy(() -> new TemplateAdminService.Options(Set.of(), 10, 1, List.of(), twoForWhatsApp))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("whatsapp");
        assertThat(new TemplateAdminService.Options(Set.of(), 10, 1).catalogs()).isEmpty();
    }
}
