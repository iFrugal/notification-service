package com.lazydevs.notification.channel.whatsapp;

import com.lazydevs.notification.api.template.TemplateKey;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.Category;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.Status;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateLookup.Outcome;
import com.lazydevs.notification.core.config.NotificationCoreAutoConfiguration;
import com.lazydevs.notification.core.config.NotificationCoreDefaultsAutoConfiguration;
import com.lazydevs.notification.core.config.NotificationTemplateStoreAutoConfiguration;
import com.lazydevs.notification.core.template.admin.TemplateAdminService;
import com.lazydevs.notification.core.template.admin.TemplateCheckResult;
import com.lazydevs.notification.core.template.admin.TemplateDetail;
import com.lazydevs.notification.core.template.store.InMemoryTemplateStore;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DD-45: the WhatsApp catalog with a definition source: preview payload, refresh, seeded
 * sample model, a failing source, and the wiring of a source bean.
 */
class WhatsAppTemplateCatalogDefinitionsTest {

    private static final WhatsAppTemplateBinding ORDER = new WhatsAppTemplateBinding("order_shipped", "en",
            List.of(), List.of("customerName", "orderNumber"),
            List.of(new WhatsAppTemplateBinding.Button(0, "url", "trackingToken")));
    private static final String ORDER_JSON = WhatsAppTemplateCatalog.toJson(ORDER);
    private static final WhatsAppTemplateDefinition APPROVED = new WhatsAppTemplateDefinition("order_shipped", "en",
            Status.APPROVED, Category.UTILITY, null, null, null, "Dear {{1}}, order {{2}} shipped", null, List.of(),
            Instant.parse("2026-12-06T10:15:30Z"));

    /** Answers from a fixed lookup and records its calls. */
    static final class StubSource implements WhatsAppTemplateDefinitionSource {
        final List<String> calls = new CopyOnWriteArrayList<>();
        volatile WhatsAppTemplateLookup answer = WhatsAppTemplateLookup.found(APPROVED);
        volatile RuntimeException failure;

        @Override
        public WhatsAppTemplateLookup find(String tenantId, String name, String language) {
            calls.add("find " + tenantId + " " + name + " " + language);
            if (failure != null) {
                throw failure;
            }
            return answer;
        }

        @Override
        public void evict(String tenantId, String name, String language) {
            calls.add("evict " + tenantId + " " + name + " " + language);
        }
    }

    private final StubSource source = new StubSource();
    private final WhatsAppTemplateCatalog catalog = new WhatsAppTemplateCatalog(
            new PropertiesWhatsAppTemplateRegistry(new WhatsAppProperties()), source);

    @Test
    void previewLooksUpTheBindingForTheLayersTenant() {
        Optional<Object> payload = catalog.preview(TemplateKey.of("acme", "whatsapp", "order"), ORDER_JSON,
                Map.of("customerName", "Asha", "orderNumber", "1042"));

        assertThat(payload).get().isInstanceOfSatisfying(WhatsAppTemplatePreview.class, preview -> {
            assertThat(preview.lookup()).isEqualTo(Outcome.FOUND);
            assertThat(preview.body().rendered()).isEqualTo("Dear Asha, order 1042 shipped");
            assertThat(preview.variables().buttons()).singleElement().satisfies(check -> {
                assertThat(check.ok()).isFalse();
                assertThat(check.unused()).containsExactly("trackingToken");
            });
        });
        assertThat(catalog.preview(TemplateKey.of(null, "whatsapp", "order"), ORDER_JSON, Map.of())).isPresent();
        assertThat(source.calls).containsExactly("find acme order_shipped en", "find null order_shipped en");
    }

    @Test
    void refreshEvictsThenFinds() {
        Optional<Object> payload = catalog.refresh(TemplateKey.of(null, "whatsapp", "order"), ORDER_JSON, Map.of());

        assertThat(payload).isPresent();
        assertThat(source.calls).containsExactly("evict null order_shipped en", "find null order_shipped en");
    }

    @Test
    void aFailingSourceBecomesAnUnavailablePreview() {
        source.failure = new IllegalStateException("token=secret");

        Optional<Object> payload = catalog.preview(TemplateKey.of(null, "whatsapp", "order"), ORDER_JSON, Map.of());

        assertThat(payload).get().isInstanceOfSatisfying(WhatsAppTemplatePreview.class, preview -> {
            assertThat(preview.lookup()).isEqualTo(Outcome.UNAVAILABLE);
            assertThat(preview.message()).contains("IllegalStateException").doesNotContain("secret");
        });
    }

    @Test
    void contentThatIsNotABindingHasNoPayloadAndNoSampleModel() {
        TemplateKey key = TemplateKey.of(null, "whatsapp", "order");
        assertThat(catalog.preview(key, "{\"language\":\"en\"}", Map.of())).isEmpty();
        assertThat(catalog.preview(key, "[]", Map.of())).isEmpty();
        assertThat(catalog.sampleModel("{ nope")).isEmpty();
        assertThat(source.calls).isEmpty();
    }

    @Test
    void sampleModelListsTheBindingVariablesInOrderOnce() {
        WhatsAppTemplateBinding binding = new WhatsAppTemplateBinding("order_shipped", "en", List.of("customerName"),
                List.of("customerName", "orderNumber"), List.of(new WhatsAppTemplateBinding.Button(0, "url", "token")));

        assertThat(catalog.sampleModel(WhatsAppTemplateCatalog.toJson(binding)))
                .containsExactly(Map.entry("customerName", ""), Map.entry("orderNumber", ""), Map.entry("token", ""));
    }

    /** Meta's examples: more body examples than the binding has variables, and a URL suffix. */
    private static final WhatsAppTemplateDefinition WITH_EXAMPLES = new WhatsAppTemplateDefinition("order_shipped",
            "en", Status.APPROVED, Category.UTILITY, null, null,
            new WhatsAppTemplateDefinition.Header(WhatsAppTemplateDefinition.HeaderFormat.TEXT, "Hi {{1}}",
                    List.of("")),
            "Hi {{1}}, {{2}} has set up {{3}}", List.of("Priya", "Arjun from Example Shop", "an interview"),
            null, List.of(new WhatsAppTemplateDefinition.Button(WhatsAppTemplateDefinition.ButtonType.URL, "Open",
                    "https://app.example/i/{{1}}", null, "abc123")),
            Instant.parse("2026-12-06T10:15:30Z"));

    @Test
    void keyedSampleModelFillsTheBindingKeysWithTheProvidersExamplesByPosition() {
        source.answer = WhatsAppTemplateLookup.found(WITH_EXAMPLES);
        WhatsAppTemplateBinding binding = new WhatsAppTemplateBinding("order_shipped", "en", List.of("candidate"),
                List.of("candidate", "recruiter"), List.of(new WhatsAppTemplateBinding.Button(0, "url", "token")));

        Map<String, Object> model = catalog.sampleModel(TemplateKey.of("acme", "whatsapp", "order"),
                WhatsAppTemplateCatalog.toJson(binding));

        assertThat(model).as("the empty header example gives way to the body's; the third example has no key")
                .containsExactly(Map.entry("candidate", "Priya"),
                        Map.entry("recruiter", "Arjun from Example Shop"), Map.entry("token", "abc123"));
        assertThat(source.calls).containsExactly("find acme order_shipped en");
    }

    @Test
    void keyedSampleModelLeavesKeysWithoutAnExampleEmpty() {
        source.answer = WhatsAppTemplateLookup.found(new WhatsAppTemplateDefinition("order_shipped", "en",
                Status.APPROVED, Category.UTILITY, null, null, null, "Dear {{1}}, order {{2}} shipped",
                List.of("Priya"), null, List.of(), Instant.parse("2026-12-06T10:15:30Z")));
        TemplateKey key = TemplateKey.of("acme", "whatsapp", "order");

        assertThat(catalog.sampleModel(key, ORDER_JSON)).containsExactly(Map.entry("customerName", "Priya"),
                Map.entry("orderNumber", ""), Map.entry("trackingToken", ""));

        source.answer = WhatsAppTemplateLookup.found(APPROVED);
        assertThat(catalog.sampleModel(key, ORDER_JSON)).as("a template without examples")
                .containsExactly(Map.entry("customerName", ""), Map.entry("orderNumber", ""),
                        Map.entry("trackingToken", ""));
    }

    @Test
    void keyedSampleModelWithoutADefinitionKeepsEmptyValues() {
        TemplateKey key = TemplateKey.of("acme", "whatsapp", "order");
        Map<String, Object> empty = catalog.sampleModel(ORDER_JSON);
        assertThat(empty).containsExactly(Map.entry("customerName", ""), Map.entry("orderNumber", ""),
                Map.entry("trackingToken", ""));

        for (WhatsAppTemplateLookup lookup : List.of(WhatsAppTemplateLookup.notFound("no such template"),
                WhatsAppTemplateLookup.unavailable("Meta answered HTTP 500"),
                WhatsAppTemplateLookup.notConnected("not connected"))) {
            source.answer = lookup;
            assertThat(catalog.sampleModel(key, ORDER_JSON)).as(lookup.outcome().name()).isEqualTo(empty);
        }
        source.answer = null;
        assertThat(catalog.sampleModel(key, ORDER_JSON)).isEqualTo(empty);
        source.failure = new IllegalStateException("token=secret");
        assertThat(catalog.sampleModel(key, ORDER_JSON)).isEqualTo(empty);
        assertThat(catalog.sampleModel(key, "{ nope")).isEmpty();
    }

    @Test
    void withoutASourceTheCatalogAddsNothing() {
        WhatsAppTemplateCatalog plain = new WhatsAppTemplateCatalog(
                new PropertiesWhatsAppTemplateRegistry(new WhatsAppProperties()));
        TemplateKey key = TemplateKey.of(null, "whatsapp", "order");

        assertThat(plain.definitions()).isEmpty();
        assertThat(plain.preview(key, ORDER_JSON, Map.of())).isEmpty();
        assertThat(plain.refresh(key, ORDER_JSON, Map.of())).isEmpty();
        assertThat(plain.sampleModel(ORDER_JSON)).isEmpty();
        assertThat(plain.sampleModel(key, ORDER_JSON)).isEmpty();
    }

    @Test
    void fromJsonReadsTheStoreShapeAndRefusesOtherContent() {
        assertThat(WhatsAppTemplateCatalog.fromJson(ORDER_JSON)).isEqualTo(ORDER);
        assertThat(WhatsAppTemplateCatalog.fromJson(
                "{\"name\":\"n\",\"language\":\"en\",\"buttons\":[{\"index\":1,\"sub-type\":\"QUICK-REPLY\","
                        + "\"variable\":\"p\"}]}").buttons())
                .containsExactly(new WhatsAppTemplateBinding.Button(1, "quick_reply", "p"));
        for (String bad : List.of("{ nope", "[]", "{\"name\":\"n\"}", "{\"name\":\"n\",\"language\":\"en\","
                + "\"buttons\":{}}", "{\"name\":\"n\",\"language\":\"en\",\"buttons\":[{}]}")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> WhatsAppTemplateCatalog.fromJson(bad))
                    .as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void autoConfiguration_aSourceBeanTurnsOnTheRichPreview() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(NotificationCoreAutoConfiguration.class,
                        NotificationCoreDefaultsAutoConfiguration.class,
                        NotificationTemplateStoreAutoConfiguration.class, WhatsAppChannelAutoConfiguration.class))
                .withBean(InMemoryTemplateStore.class, () -> new InMemoryTemplateStore(4096))
                .withBean(WhatsAppTemplateDefinitionSource.class, () -> source)
                .withPropertyValues("notification.whatsapp.templates.default.order.name=order_shipped",
                        "notification.whatsapp.templates.default.order.language=en",
                        "notification.whatsapp.templates.default.order.body[0]=customerName",
                        "notification.whatsapp.templates.default.order.body[1]=orderNumber",
                        "notification.template.legacy-helpers=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(WhatsAppTemplateCatalog.class).definitions()).contains(source);
                    TemplateAdminService admin = context.getBean(TemplateAdminService.class);
                    TemplateKey key = TemplateKey.of("acme", "whatsapp", "order");

                    TemplateDetail detail = admin.get(key);
                    assertThat(detail.sampleModel()).containsExactly(Map.entry("customerName", ""),
                            Map.entry("orderNumber", ""));
                    TemplateCheckResult preview = admin.preview(key, detail.inheritedContent(),
                            Map.of("customerName", "Asha", "orderNumber", "7"));
                    assertThat(preview.text()).isEqualTo(detail.inheritedContent());
                    assertThat(preview.payload()).isInstanceOfSatisfying(WhatsAppTemplatePreview.class,
                            p -> assertThat(p.body().rendered()).isEqualTo("Dear Asha, order 7 shipped"));

                    TemplateCheckResult refreshed = admin.refresh(key);
                    assertThat(refreshed.payload()).isInstanceOf(WhatsAppTemplatePreview.class);
                    assertThat(source.calls).contains("evict acme order_shipped en");
                });
    }

    /** Caches what "Meta" answered until evicted, as the Meta source does. */
    static final class CachingSource implements WhatsAppTemplateDefinitionSource {
        volatile WhatsAppTemplateLookup atMeta;
        volatile WhatsAppTemplateLookup cached;
        final List<String> calls = new CopyOnWriteArrayList<>();

        @Override
        public WhatsAppTemplateLookup find(String tenantId, String name, String language) {
            if (cached == null) {
                calls.add("fetch");
                cached = atMeta;
            }
            return cached;
        }

        @Override
        public void evict(String tenantId, String name, String language) {
            calls.add("evict");
            cached = null;
        }
    }

    private static WhatsAppTemplateDefinition invite(String candidate, String recruiter) {
        return new WhatsAppTemplateDefinition("order_shipped", "en", Status.APPROVED, Category.UTILITY, null, null,
                null, "Hi {{1}}, {{2}} has set up an interview", List.of(candidate, recruiter), null, List.of(),
                Instant.parse("2026-12-06T10:15:30Z"));
    }

    @Test
    void autoConfiguration_refreshShowsTheExamplesMetaHasNow_notTheCachedOnes() {
        CachingSource caching = new CachingSource();
        caching.atMeta = WhatsAppTemplateLookup.found(invite("Priya", "Arjun"));
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(NotificationCoreAutoConfiguration.class,
                        NotificationCoreDefaultsAutoConfiguration.class,
                        NotificationTemplateStoreAutoConfiguration.class, WhatsAppChannelAutoConfiguration.class))
                .withBean(InMemoryTemplateStore.class, () -> new InMemoryTemplateStore(4096))
                .withBean(WhatsAppTemplateDefinitionSource.class, () -> caching)
                .withPropertyValues("notification.whatsapp.templates.default.invite.name=order_shipped",
                        "notification.whatsapp.templates.default.invite.language=en",
                        "notification.whatsapp.templates.default.invite.body[0]=candidate",
                        "notification.whatsapp.templates.default.invite.body[1]=recruiter",
                        "notification.template.legacy-helpers=false")
                .run(context -> {
                    TemplateAdminService admin = context.getBean(TemplateAdminService.class);
                    TemplateKey key = TemplateKey.of("acme", "whatsapp", "invite");
                    assertThat(admin.get(key).sampleModel()).containsEntry("candidate", "Priya");

                    caching.atMeta = WhatsAppTemplateLookup.found(invite("Meena", "Ravi"));
                    assertThat(admin.get(key).sampleModel()).as("still cached").containsEntry("candidate", "Priya");

                    TemplateCheckResult refreshed = admin.refresh(key);
                    assertThat(refreshed.payload()).isInstanceOfSatisfying(WhatsAppTemplatePreview.class, p -> {
                        assertThat(p.body().rendered()).isEqualTo("Hi Meena, Ravi has set up an interview");
                        assertThat(p.body().segments().get(1).sampleSource()).isEqualTo("meta-example");
                    });
                    assertThat(caching.calls).containsExactly("fetch", "evict", "fetch");
                    assertThat(admin.get(key).sampleModel()).containsEntry("candidate", "Meena")
                            .containsEntry("recruiter", "Ravi");
                });
    }

    @Test
    void autoConfiguration_theAdminServiceSeedsAndPreviewsTheProvidersExamples() {
        source.answer = WhatsAppTemplateLookup.found(WITH_EXAMPLES);
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(NotificationCoreAutoConfiguration.class,
                        NotificationCoreDefaultsAutoConfiguration.class,
                        NotificationTemplateStoreAutoConfiguration.class, WhatsAppChannelAutoConfiguration.class))
                .withBean(InMemoryTemplateStore.class, () -> new InMemoryTemplateStore(4096))
                .withBean(WhatsAppTemplateDefinitionSource.class, () -> source)
                .withPropertyValues("notification.whatsapp.templates.default.invite.name=order_shipped",
                        "notification.whatsapp.templates.default.invite.language=en",
                        "notification.whatsapp.templates.default.invite.body[0]=candidate",
                        "notification.whatsapp.templates.default.invite.body[1]=recruiter",
                        "notification.template.legacy-helpers=false")
                .run(context -> {
                    TemplateAdminService admin = context.getBean(TemplateAdminService.class);
                    TemplateKey key = TemplateKey.of("acme", "whatsapp", "invite");

                    TemplateDetail detail = admin.get(key);
                    assertThat(detail.sampleModel()).containsExactly(Map.entry("candidate", "Priya"),
                            Map.entry("recruiter", "Arjun from Example Shop"));

                    TemplateCheckResult noModel = admin.preview(key, detail.inheritedContent(), Map.of());
                    assertThat(noModel.payload()).isInstanceOfSatisfying(WhatsAppTemplatePreview.class, p -> {
                        assertThat(p.body().rendered())
                                .isEqualTo("Hi Priya, Arjun from Example Shop has set up {{3}}");
                        assertThat(p.body().segments().get(1).sampleSource()).isEqualTo("meta-example");
                    });

                    TemplateCheckResult typed = admin.preview(key, detail.inheritedContent(),
                            Map.of("candidate", "Asha", "recruiter", ""));
                    assertThat(typed.payload()).isInstanceOfSatisfying(WhatsAppTemplatePreview.class,
                            p -> assertThat(p.body().rendered())
                                    .isEqualTo("Hi Asha, Arjun from Example Shop has set up {{3}}"));
                });
    }
}
