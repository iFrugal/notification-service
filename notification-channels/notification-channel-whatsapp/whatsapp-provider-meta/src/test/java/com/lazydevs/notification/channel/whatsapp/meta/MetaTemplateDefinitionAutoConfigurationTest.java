package com.lazydevs.notification.channel.whatsapp.meta;

import com.lazydevs.notification.api.template.TemplateKey;
import com.lazydevs.notification.channel.whatsapp.WhatsAppChannelAutoConfiguration;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateCatalog;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinitionSource;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateLookup;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateLookup.Outcome;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplatePreview;
import com.lazydevs.notification.channel.whatsapp.meta.MetaStubServer.StubResponse;
import com.lazydevs.notification.core.config.NotificationCoreAutoConfiguration;
import com.lazydevs.notification.core.config.NotificationCoreDefaultsAutoConfiguration;
import com.lazydevs.notification.core.config.NotificationTemplateStoreAutoConfiguration;
import com.lazydevs.notification.core.template.admin.TemplateAdminService;
import com.lazydevs.notification.core.template.admin.TemplateCheckResult;
import com.lazydevs.notification.core.template.admin.TemplateDetail;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DD-45: the definition source is opt-in (Meta module, a WABA id or {@code enabled=true}, and a
 * template store), feeds the WhatsApp catalog, and leaves hosts without it on the 1.6.0 behaviour.
 */
class MetaTemplateDefinitionAutoConfigurationTest {

    private static final String PREFIX = "notification.tenants.default.channels.whatsapp.providers.meta.properties.";
    private static final String APPROVED = """
            {"name":"order_shipped","language":"en","status":"APPROVED","category":"UTILITY",
             "components":[{"type":"BODY","text":"Dear {{1}}, order {{2}} shipped. {{3}}"},
              {"type":"BUTTONS","buttons":[{"type":"URL","text":"Track","url":"https://shop.example/t/{{1}}"}]}]}""";

    private final MetaStubServer stub = new MetaStubServer();

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(NotificationCoreAutoConfiguration.class,
                    NotificationCoreDefaultsAutoConfiguration.class, NotificationTemplateStoreAutoConfiguration.class,
                    WhatsAppChannelAutoConfiguration.class, MetaWhatsAppProviderAutoConfiguration.class,
                    MetaTemplateDefinitionAutoConfiguration.class))
            .withPropertyValues(
                    "notification.template.legacy-helpers=false",
                    "notification.whatsapp.templates.default.order.name=order_shipped",
                    "notification.whatsapp.templates.default.order.language=en",
                    "notification.whatsapp.templates.default.order.body[0]=customerName",
                    "notification.whatsapp.templates.default.order.body[1]=orderNumber",
                    "notification.whatsapp.templates.default.order.buttons[0].index=0",
                    "notification.whatsapp.templates.default.order.buttons[0].sub-type=url",
                    "notification.whatsapp.templates.default.order.buttons[0].variable=trackingToken",
                    PREFIX + "base-url=" + stub.baseUri(),
                    PREFIX + "access-token=" + MetaStubServer.ACCESS_TOKEN,
                    PREFIX + "phone-number-id=" + MetaStubServer.PHONE_NUMBER_ID);

    @AfterEach
    void tearDown() {
        stub.close();
    }

    @Test
    void withAWabaIdAndAStore_previewShowsTheApprovedTemplate_andRefreshAsksMetaAgain() {
        stub.enqueue(StubResponse.of(200, MetaTemplateDefinitionSourceTest.page(APPROVED, null)),
                StubResponse.of(200, MetaTemplateDefinitionSourceTest.page(APPROVED, null)));
        runner.withPropertyValues("notification.template.store.type=memory",
                        PREFIX + "waba-id=" + MetaTemplateDefinitionSourceTest.WABA_ID,
                        "notification.tenant-fallback.enabled=true",
                        "notification.whatsapp.meta.template-definitions.cache-ttl=5m")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(MetaTemplateDefinitionSource.class);
                    assertThat(context.getBean(WhatsAppTemplateCatalog.class).definitions())
                            .containsSame(context.getBean(MetaTemplateDefinitionSource.class));
                    assertThat(context.getBean(MetaTemplateDefinitionProperties.class).getCacheTtl())
                            .isEqualTo(Duration.ofMinutes(5));
                    TemplateAdminService admin = context.getBean(TemplateAdminService.class);
                    TemplateKey key = TemplateKey.of("acme", "whatsapp", "order");

                    TemplateDetail detail = admin.get(key);
                    assertThat(detail.sampleModel()).containsOnlyKeys("customerName", "orderNumber", "trackingToken");
                    TemplateCheckResult preview = admin.preview(key, detail.inheritedContent(),
                            Map.of("customerName", "Asha", "orderNumber", "1042", "trackingToken", "ABC"));

                    assertThat(preview.ok()).isTrue();
                    assertThat(preview.text()).isEqualTo(detail.inheritedContent());
                    assertThat(preview.payload()).isInstanceOfSatisfying(WhatsAppTemplatePreview.class, p -> {
                        assertThat(p.lookup()).isEqualTo(Outcome.FOUND);
                        assertThat(p.body().rendered()).isEqualTo("Dear Asha, order 1042 shipped. {{3}}");
                        assertThat(p.buttons().getFirst().resolvedUrl()).isEqualTo("https://shop.example/t/ABC");
                        assertThat(p.variables().ok()).isFalse();
                        assertThat(p.variables().body().missing()).containsExactly("{{3}}");
                    });
                    admin.preview(key, detail.inheritedContent(), Map.of());
                    assertThat(stub.requests()).as("cached").hasSize(1);

                    assertThat(admin.refresh(key).payload()).isInstanceOf(WhatsAppTemplatePreview.class);
                    assertThat(stub.requests()).hasSize(2);
                    assertThat(stub.requests()).allSatisfy(r -> assertThat(r.method()).isEqualTo("GET"));
                });
    }

    @Test
    void withoutAWabaId_thereIsNoSource_andTheAdminBehavesAsIn160() {
        runner.withPropertyValues("notification.template.store.type=memory").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(WhatsAppTemplateDefinitionSource.class);
            assertThat(context).doesNotHaveBean(MetaTemplateConnectionResolver.class);
            assertThat(context.getBean(WhatsAppTemplateCatalog.class).definitions()).isEmpty();
            TemplateAdminService admin = context.getBean(TemplateAdminService.class);
            TemplateDetail detail = admin.get(TemplateKey.of(null, "whatsapp", "order"));
            assertThat(detail.sampleModel()).isEmpty();
            TemplateCheckResult preview = admin.preview(detail.key(), detail.builtInContent(), Map.of());
            assertThat(preview.text()).isEqualTo(detail.builtInContent());
            assertThat(preview.payload()).isNull();
            assertThat(stub.requests()).isEmpty();
        });
    }

    @Test
    void withoutATemplateStore_thereIsNoSource() {
        runner.withPropertyValues(PREFIX + "waba-id=" + MetaTemplateDefinitionSourceTest.WABA_ID).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(WhatsAppTemplateDefinitionSource.class);
            assertThat(context).doesNotHaveBean(TemplateAdminService.class);
        });
    }

    @Test
    void enabledOverridesTheWabaIdDetectionBothWays() {
        runner.withPropertyValues("notification.template.store.type=memory",
                        PREFIX + "waba-id=" + MetaTemplateDefinitionSourceTest.WABA_ID,
                        "notification.whatsapp.meta.template-definitions.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(WhatsAppTemplateDefinitionSource.class));

        runner.withPropertyValues("notification.template.store.type=memory",
                        "notification.whatsapp.meta.template-definitions.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(MetaTemplateDefinitionSource.class);
                    WhatsAppTemplateLookup lookup = context.getBean(MetaTemplateDefinitionSource.class)
                            .find(null, "order_shipped", "en");
                    assertThat(lookup.outcome()).as("no WABA id anywhere").isEqualTo(Outcome.NOT_CONNECTED);
                    TemplateAdminService admin = context.getBean(TemplateAdminService.class);
                    TemplateDetail detail = admin.get(TemplateKey.of(null, "whatsapp", "order"));
                    assertThat(admin.preview(detail.key(), detail.builtInContent(), Map.of()).payload())
                            .isInstanceOfSatisfying(WhatsAppTemplatePreview.class,
                                    p -> assertThat(p.lookup()).isEqualTo(Outcome.NOT_CONNECTED));
                });
    }

    @Test
    void userBeansReplaceTheSourceAndTheResolver() {
        WhatsAppTemplateDefinitionSource own = (tenant, name, language) ->
                WhatsAppTemplateLookup.notFound("own");
        runner.withPropertyValues("notification.template.store.type=memory",
                        PREFIX + "waba-id=" + MetaTemplateDefinitionSourceTest.WABA_ID)
                .withBean(WhatsAppTemplateDefinitionSource.class, () -> own)
                .run(context -> {
                    assertThat(context).doesNotHaveBean(MetaTemplateDefinitionSource.class);
                    assertThat(context.getBean(WhatsAppTemplateCatalog.class).definitions()).containsSame(own);
                });

        MetaTemplateConnectionResolver resolver = tenant -> java.util.Optional.empty();
        runner.withPropertyValues("notification.template.store.type=memory",
                        PREFIX + "waba-id=" + MetaTemplateDefinitionSourceTest.WABA_ID)
                .withBean(MetaTemplateConnectionResolver.class, () -> resolver)
                .run(context -> {
                    assertThat(context).doesNotHaveBean(PropertiesMetaTemplateConnectionResolver.class);
                    assertThat(context.getBean(MetaTemplateDefinitionSource.class).find(null, "x", "en").outcome())
                            .isEqualTo(Outcome.NOT_CONNECTED);
                });
    }
}
