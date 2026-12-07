package com.lazydevs.notification.core.template.admin;

import com.lazydevs.notification.api.template.TemplateKey;
import com.lazydevs.notification.api.template.TemplateStoreException;
import com.lazydevs.notification.api.template.TemplateStoreException.Reason;
import com.lazydevs.notification.api.template.TemplateVersion;
import com.lazydevs.notification.core.config.NotificationProperties;
import com.lazydevs.notification.core.template.NotificationTemplateEngine;
import com.lazydevs.notification.core.template.ResourceLoaderTemplateSource;
import com.lazydevs.notification.core.template.store.InMemoryTemplateStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * DD-45: a catalog's structured preview payload, the refresh operation and the seeded sample
 * model in the admin service; a catalog without them behaves as in 1.6.0.
 */
class TemplateAdminServiceCatalogPreviewTest {

    private static final String ORDER = "{\n  \"name\" : \"order_shipped\",\n  \"language\" : \"en\"\n}";
    private static final String DRAFT = "{\n  \"name\" : \"order_shipped_v2\",\n  \"language\" : \"en\"\n}";
    private static final TemplateKey DEFAULT_ORDER = TemplateKey.of(null, "whatsapp", "ORDER");
    private static final TemplateKey ACME_ORDER = TemplateKey.of("acme", "whatsapp", "ORDER");

    @TempDir
    Path dir;

    private InMemoryTemplateStore store;
    private NotificationTemplateEngine engine;
    private ResourceLoaderTemplateSource source;
    private final RecordingCatalog catalog = new RecordingCatalog();

    /** A catalog with one default binding that records its preview and refresh calls. */
    static final class RecordingCatalog implements TemplateCatalog {
        final List<String> calls = new CopyOnWriteArrayList<>();
        volatile boolean fail;

        @Override
        public String channel() {
            return "whatsapp";
        }

        @Override
        public Set<String> tenants() {
            return Set.of();
        }

        @Override
        public Map<String, String> templates(String tenantId) {
            return tenantId == null ? Map.of("ORDER", ORDER) : Map.of();
        }

        @Override
        public Optional<Object> preview(TemplateKey key, String content, Map<String, Object> model) {
            calls.add("preview " + key.tenantDirectory() + " " + name(content));
            if (fail) {
                throw new IllegalStateException("boom");
            }
            return Optional.of(Map.of("name", name(content), "model", model));
        }

        @Override
        public Optional<Object> refresh(TemplateKey key, String content, Map<String, Object> model) {
            calls.add("refresh " + key.tenantDirectory() + " " + name(content));
            return Optional.of(Map.of("name", name(content), "refreshed", true, "model", model));
        }

        @Override
        public Map<String, Object> sampleModel(String content) {
            return Map.of("customerName", "");
        }

        private static String name(String content) {
            return content.contains("_v2") ? "order_shipped_v2" : "order_shipped";
        }
    }

    /** The 1.6.0 catalog shape: no preview, refresh or sample model of its own. */
    record PlainCatalog() implements TemplateCatalog {
        @Override
        public String channel() {
            return "whatsapp";
        }

        @Override
        public Set<String> tenants() {
            return Set.of();
        }

        @Override
        public Map<String, String> templates(String tenantId) {
            return tenantId == null ? Map.of("ORDER", ORDER) : Map.of();
        }
    }

    @BeforeEach
    void setUp() {
        NotificationProperties properties = new NotificationProperties();
        properties.getTemplate().setBasePath(dir.toUri().toString());
        properties.getTemplate().setLegacyHelpers(false);
        store = new InMemoryTemplateStore(4096);
        source = new ResourceLoaderTemplateSource(new DefaultResourceLoader(), properties);
        engine = new NotificationTemplateEngine(properties, source, store);
    }

    private TemplateAdminService service(TemplateCatalog... catalogs) {
        return new TemplateAdminService(engine, source, store, new TemplateAdminService.Options(
                TemplateAdminService.DEFAULT_EDITABLE_CHANNELS, 4096, 50, List.of(), List.of(catalogs)),
                TemplateSampleProvider.NONE, key -> { });
    }

    @Test
    void previewCarriesTheCatalogPayloadNextToTheJson() {
        TemplateCheckResult preview = service(catalog).preview(ACME_ORDER, ORDER, Map.of("customerName", "Asha"));

        assertThat(preview.ok()).isTrue();
        assertThat(preview.text()).isEqualTo(ORDER);
        assertThat(preview.payload()).isEqualTo(Map.of("name", "order_shipped",
                "model", Map.of("customerName", "Asha")));
        assertThat(catalog.calls).containsExactly("preview acme order_shipped");
    }

    @Test
    void validateAndInvalidJsonNeverAskTheCatalog() {
        TemplateAdminService service = service(catalog);

        assertThat(service.validate(DEFAULT_ORDER, ORDER, Map.of()).payload()).isNull();
        TemplateCheckResult broken = service.preview(DEFAULT_ORDER, "{ not json", Map.of());
        assertThat(broken.ok()).isFalse();
        assertThat(broken.payload()).isNull();
        assertThat(catalog.calls).isEmpty();
    }

    @Test
    void aFailingCatalogLeavesThePreviewWithoutPayload() {
        catalog.fail = true;

        TemplateCheckResult preview = service(catalog).preview(DEFAULT_ORDER, ORDER, null);

        assertThat(preview.ok()).isTrue();
        assertThat(preview.text()).isEqualTo(ORDER);
        assertThat(preview.payload()).isNull();
    }

    @Test
    void refreshFetchesTheEffectiveAndTheDraftContentAgainAndPreviewsTheEffectiveOne() {
        TemplateAdminService service = service(catalog);
        store.saveDraft(DEFAULT_ORDER, TemplateVersion.JSON, DRAFT, null, 0, "ann", null);

        TemplateCheckResult refreshed = service.refresh(DEFAULT_ORDER);

        assertThat(refreshed.ok()).isTrue();
        assertThat(refreshed.text()).isEqualTo(ORDER);
        assertThat(refreshed.payload()).as("no catalog seed: it may come from the definition being refreshed")
                .isEqualTo(Map.of("name", "order_shipped", "refreshed", true, "model", Map.of()));
        assertThat(catalog.calls).containsExactly("refresh default order_shipped_v2",
                "refresh default order_shipped");
    }

    @Test
    void refreshOfATenantWithoutItsOwnBindingUsesTheInheritedOne() {
        TemplateCheckResult refreshed = service(catalog).refresh(ACME_ORDER);

        assertThat(refreshed.text()).isEqualTo(ORDER);
        assertThat(catalog.calls).containsExactly("refresh acme order_shipped");
    }

    @Test
    void refreshIsRefusedForAChannelWithoutCatalogAndForAMissingTemplate() {
        TemplateAdminService service = service(catalog);

        TemplateStoreException email = catchThrowableOfType(TemplateStoreException.class,
                () -> service.refresh(TemplateKey.of(null, "email", "WELCOME")));
        assertThat(email.getReason()).isEqualTo(Reason.INVALID_REQUEST);
        TemplateStoreException missing = catchThrowableOfType(TemplateStoreException.class,
                () -> service.refresh(TemplateKey.of(null, "whatsapp", "NOPE")));
        assertThat(missing.getReason()).isEqualTo(Reason.NOT_FOUND);
    }

    @Test
    void getSeedsTheSampleModelFromTheCatalogOnlyWhenNothingElseHasOne() {
        TemplateAdminService service = service(catalog);
        assertThat(service.get(DEFAULT_ORDER).sampleModel()).isEqualTo(Map.of("customerName", ""));

        TemplateAdminService withSamples = new TemplateAdminService(engine, source, store,
                new TemplateAdminService.Options(TemplateAdminService.DEFAULT_EDITABLE_CHANNELS, 4096, 50, List.of(),
                        List.of(catalog)), key -> Optional.of(Map.of("customerName", "Asha")), key -> { });
        assertThat(withSamples.get(DEFAULT_ORDER).sampleModel()).isEqualTo(Map.of("customerName", "Asha"));
    }

    /** A 1.7.1 catalog whose sample model depends on the layer, as one filled with provider examples. */
    static final class KeyedSampleCatalog implements TemplateCatalog {
        final List<TemplateKey> keys = new CopyOnWriteArrayList<>();
        volatile boolean fail;

        @Override
        public String channel() {
            return "whatsapp";
        }

        @Override
        public Set<String> tenants() {
            return Set.of();
        }

        @Override
        public Map<String, String> templates(String tenantId) {
            return tenantId == null ? Map.of("ORDER", ORDER) : Map.of();
        }

        @Override
        public Map<String, Object> sampleModel(String content) {
            return Map.of("customerName", "");
        }

        @Override
        public Map<String, Object> sampleModel(TemplateKey key, String content) {
            keys.add(key);
            if (fail) {
                throw new IllegalStateException("boom");
            }
            return Map.of("customerName", "Priya");
        }
    }

    @Test
    void getSeedsTheKeyedSampleModelForTheLayer_belowAStoredOne() {
        KeyedSampleCatalog keyed = new KeyedSampleCatalog();
        TemplateAdminService service = service(keyed);

        assertThat(service.get(ACME_ORDER).sampleModel()).isEqualTo(Map.of("customerName", "Priya"));
        assertThat(keyed.keys).containsExactly(ACME_ORDER);

        store.saveDraft(ACME_ORDER, TemplateVersion.JSON, ORDER, "{\"customerName\":\"Asha\"}", 0, "ann", null);
        assertThat(service.get(ACME_ORDER).sampleModel()).as("a stored sample model wins")
                .isEqualTo(Map.of("customerName", "Asha"));
        assertThat(keyed.keys).hasSize(1);

        keyed.fail = true;
        assertThat(service.get(DEFAULT_ORDER).sampleModel()).as("a failing catalog seeds nothing").isEmpty();
    }

    @Test
    void refreshNeverReadsTheCatalogSeed_butKeepsAStoredSampleModel() {
        KeyedSampleCatalog keyed = new KeyedSampleCatalog();
        TemplateAdminService service = service(keyed);

        service.refresh(ACME_ORDER);
        assertThat(keyed.keys).as("the seed would read the definition before it is fetched again").isEmpty();

        store.saveDraft(ACME_ORDER, TemplateVersion.JSON, ORDER, "{\"customerName\":\"Asha\"}", 0, "ann", null);
        TemplateAdminService recording = service(catalog);
        store.saveDraft(DEFAULT_ORDER, TemplateVersion.JSON, ORDER, "{\"customerName\":\"Asha\"}", 0, "ann", null);
        assertThat(recording.refresh(DEFAULT_ORDER).payload()).isEqualTo(Map.of("name", "order_shipped",
                "refreshed", true, "model", Map.of("customerName", "Asha")));
    }

    @Test
    void aCatalogWithoutTheNewMethodsBehavesAsIn160() {
        TemplateAdminService service = service(new PlainCatalog());

        TemplateCheckResult preview = service.preview(DEFAULT_ORDER, ORDER, Map.of("customerName", "Asha"));
        assertThat(preview.payload()).isNull();
        assertThat(preview.text()).isEqualTo(ORDER);
        assertThat(service.get(DEFAULT_ORDER).sampleModel()).isEmpty();
        TemplateCheckResult refreshed = service.refresh(DEFAULT_ORDER);
        assertThat(refreshed.payload()).isNull();
        assertThat(refreshed.text()).isEqualTo(ORDER);
    }
}
