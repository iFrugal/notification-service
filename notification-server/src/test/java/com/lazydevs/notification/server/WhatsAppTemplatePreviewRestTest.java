package com.lazydevs.notification.server;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * DD-45 end to end: the standalone server with WhatsApp, a template store, the template admin
 * API and {@code WHATSAPP_META_WABA_ID}, against a loopback Graph API. The WhatsApp preview
 * returns the approved template as JSON over REST, refresh asks Meta again, and without the
 * WABA id the preview is the 1.6.0 one.
 */
class WhatsAppTemplatePreviewRestTest {

    private static final String TOKEN = "stub-access-token";
    private static final String WABA_ID = "200000000000002";
    private static final String TEMPLATE = "notification.whatsapp.templates.default.order-shipped.";
    private static final String TEMPLATES_PAGE = """
            {"data":[{"name":"order_shipped","language":"en","status":"PAUSED","category":"UTILITY",
              "quality_score":{"score":"RED"},"rejected_reason":"NONE",
              "components":[
                {"type":"HEADER","format":"TEXT","text":"Order {{1}}"},
                {"type":"BODY","text":"Hi {{1}}, order {{2}} is on its way. {{3}}"},
                {"type":"FOOTER","text":"Example Shop"},
                {"type":"BUTTONS","buttons":[{"type":"URL","text":"Track","url":"https://shop.example/t/{{1}}"}]}]}]}""";

    /** The same template with the examples Meta stores on it. */
    private static final String TEMPLATES_PAGE_WITH_EXAMPLES = """
            {"data":[{"name":"order_shipped","language":"en","status":"APPROVED","category":"UTILITY",
              "components":[
                {"type":"HEADER","format":"TEXT","text":"Order {{1}}","example":{"header_text":["5531"]}},
                {"type":"BODY","text":"Hi {{1}}, order {{2}} is on its way. {{3}}",
                 "example":{"body_text":[["Priya","5531","Track it below."]]}},
                {"type":"FOOTER","text":"Example Shop"},
                {"type":"BUTTONS","buttons":[{"type":"URL","text":"Track","url":"https://shop.example/t/{{1}}",
                  "example":["https://shop.example/t/XYZ789"]}]}]}]}""";

    private final List<String> metaCalls = new CopyOnWriteArrayList<>();
    private volatile String templatesPage = TEMPLATES_PAGE;
    private final HttpServer meta = graphApi();

    @AfterEach
    void stopMeta() {
        meta.stop(0);
    }

    private HttpServer graphApi() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/", exchange -> {
                try (exchange) {
                    metaCalls.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + " "
                            + exchange.getRequestHeaders().getFirst("Authorization"));
                    byte[] body = templatesPage.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(body);
                    }
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private WebApplicationContextRunner runner() {
        return new WebApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(NotificationServerApplication.class)
                .withPropertyValues(
                        "notification.kafka.enabled=false",
                        "notification.template.store.type=memory",
                        "notification.template.legacy-helpers=false",
                        "notification.rest.admin.templates.enabled=true",
                        "WHATSAPP_ENABLED=true",
                        "WHATSAPP_META_PHONE_NUMBER_ID=100000000000001",
                        "WHATSAPP_META_ACCESS_TOKEN=" + TOKEN,
                        "notification.tenants.default.channels.whatsapp.providers.meta.properties.base-url=http://127.0.0.1:"
                                + meta.getAddress().getPort(),
                        TEMPLATE + "name=order_shipped",
                        TEMPLATE + "language=en",
                        TEMPLATE + "header[0]=orderNumber",
                        TEMPLATE + "body[0]=customerName",
                        TEMPLATE + "body[1]=orderNumber",
                        TEMPLATE + "buttons[0].index=0",
                        TEMPLATE + "buttons[0].sub-type=url",
                        TEMPLATE + "buttons[0].variable=trackingToken");
    }

    private static String previewBody(String content) {
        return previewBody(content, "{\"customerName\":\"Asha\",\"orderNumber\":\"1042\",\"trackingToken\":\"ABC123\"}");
    }

    private static String previewBody(String content, String model) {
        String escaped = content.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
        return "{\"content\":\"" + escaped + "\",\"model\":" + model + "}";
    }

    @Test
    void previewOverRest_returnsTheApprovedTemplate_andRefreshAsksMetaAgain() {
        runner().withPropertyValues("WHATSAPP_META_WABA_ID=" + WABA_ID).run(context -> {
            assertThat(context).hasNotFailed();
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
            String base = "/api/v1/admin/templates/whatsapp/order-shipped";

            String content = com.jayway.jsonpath.JsonPath.read(mvc.perform(get(base))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.sampleModel.customerName").value(""))
                    .andExpect(jsonPath("$.sampleModel.orderNumber").value(""))
                    .andExpect(jsonPath("$.sampleModel.trackingToken").value(""))
                    .andReturn().getResponse().getContentAsString(), "$.builtInContent");

            mvc.perform(post(base + "/preview").contentType(MediaType.APPLICATION_JSON).content(previewBody(content)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.ok").value(true))
                    .andExpect(jsonPath("$.text").value(content))
                    .andExpect(jsonPath("$.payload.channel").value("whatsapp"))
                    .andExpect(jsonPath("$.payload.lookup").value("FOUND"))
                    .andExpect(jsonPath("$.payload.message").value(nullValue()))
                    .andExpect(jsonPath("$.payload.definition.status").value("PAUSED"))
                    .andExpect(jsonPath("$.payload.definition.category").value("UTILITY"))
                    .andExpect(jsonPath("$.payload.definition.qualityRating").value("RED"))
                    .andExpect(jsonPath("$.payload.definition.reason").value("Paused by Meta; quality rating RED"))
                    .andExpect(jsonPath("$.payload.definition.fetchedAt")
                            .value(matchesPattern("\\d{4}-\\d{2}-\\d{2}T.*Z")))
                    .andExpect(jsonPath("$.payload.header.format").value("TEXT"))
                    .andExpect(jsonPath("$.payload.header.rendered").value("Order 1042"))
                    .andExpect(jsonPath("$.payload.body.raw").value("Hi {{1}}, order {{2}} is on its way. {{3}}"))
                    .andExpect(jsonPath("$.payload.body.rendered").value("Hi Asha, order 1042 is on its way. {{3}}"))
                    .andExpect(jsonPath("$.payload.body.segments[1].type").value("variable"))
                    .andExpect(jsonPath("$.payload.body.segments[1].index").value(1))
                    .andExpect(jsonPath("$.payload.body.segments[1].placeholder").value("{{1}}"))
                    .andExpect(jsonPath("$.payload.body.segments[1].key").value("customerName"))
                    .andExpect(jsonPath("$.payload.body.segments[1].value").value("Asha"))
                    .andExpect(jsonPath("$.payload.footer.rendered").value("Example Shop"))
                    .andExpect(jsonPath("$.payload.buttons[0].type").value("URL"))
                    .andExpect(jsonPath("$.payload.buttons[0].url").value("https://shop.example/t/{{1}}"))
                    .andExpect(jsonPath("$.payload.buttons[0].resolvedUrl").value("https://shop.example/t/ABC123"))
                    .andExpect(jsonPath("$.payload.variables.ok").value(false))
                    .andExpect(jsonPath("$.payload.variables.header.ok").value(true))
                    .andExpect(jsonPath("$.payload.variables.body.bound").value(2))
                    .andExpect(jsonPath("$.payload.variables.body.expected").value(3))
                    .andExpect(jsonPath("$.payload.variables.body.missing[0]").value("{{3}}"))
                    .andExpect(jsonPath("$.payload.variables.buttons[0].buttonIndex").value(0))
                    .andExpect(jsonPath("$.payload.variables.buttons[0].ok").value(true));
            assertThat(metaCalls).containsExactly("GET /v25.0/" + WABA_ID + "/message_templates Bearer " + TOKEN);

            mvc.perform(post(base + "/refresh"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.payload.lookup").value("FOUND"))
                    .andExpect(jsonPath("$.payload.body.rendered").value("Hi {{1}}, order {{2}} is on its way. {{3}}"));
            assertThat(metaCalls).hasSize(2);

            mvc.perform(post("/api/v1/admin/templates/email/welcome/refresh"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
            mvc.perform(post("/api/v1/admin/templates/whatsapp/nope/refresh"))
                    .andExpect(status().isNotFound());
        });
    }

    @Test
    void metasExamples_seedTheSampleModel_andFillAPreviewWithoutValues() {
        templatesPage = TEMPLATES_PAGE_WITH_EXAMPLES;
        runner().withPropertyValues("WHATSAPP_META_WABA_ID=" + WABA_ID).run(context -> {
            assertThat(context).hasNotFailed();
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
            String base = "/api/v1/admin/templates/whatsapp/order-shipped";

            String content = com.jayway.jsonpath.JsonPath.read(mvc.perform(get(base))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.sampleModel.orderNumber").value("5531"))
                    .andExpect(jsonPath("$.sampleModel.customerName").value("Priya"))
                    .andExpect(jsonPath("$.sampleModel.trackingToken").value("XYZ789"))
                    .andReturn().getResponse().getContentAsString(), "$.builtInContent");

            mvc.perform(post(base + "/preview").contentType(MediaType.APPLICATION_JSON)
                            .content(previewBody(content, "{\"customerName\":\"Asha\"}")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.payload.header.rendered").value("Order 5531"))
                    .andExpect(jsonPath("$.payload.body.rendered")
                            .value("Hi Asha, order 5531 is on its way. {{3}}"))
                    .andExpect(jsonPath("$.payload.body.segments[1].value").value("Asha"))
                    .andExpect(jsonPath("$.payload.body.segments[1].example").value("Priya"))
                    .andExpect(jsonPath("$.payload.body.segments[1].sampleSource").value("model"))
                    .andExpect(jsonPath("$.payload.body.segments[3].value").value("5531"))
                    .andExpect(jsonPath("$.payload.body.segments[3].sampleSource").value("meta-example"))
                    .andExpect(jsonPath("$.payload.body.segments[5].text").value("{{3}}"))
                    .andExpect(jsonPath("$.payload.body.segments[5].example").value("Track it below."))
                    .andExpect(jsonPath("$.payload.body.segments[5].sampleSource").value(nullValue()))
                    .andExpect(jsonPath("$.payload.buttons[0].resolvedUrl").value("https://shop.example/t/XYZ789"))
                    .andExpect(jsonPath("$.payload.buttons[0].example").value("XYZ789"))
                    .andExpect(jsonPath("$.payload.buttons[0].sampleSource").value("meta-example"))
                    .andExpect(jsonPath("$.payload.variables.body.missing[0]").value("{{3}}"));
            assertThat(metaCalls).as("the sample model and the preview share one cached lookup").hasSize(1);

            // Meta's examples change; a refresh shows the new ones, never the cached sample model.
            templatesPage = TEMPLATES_PAGE_WITH_EXAMPLES.replace("Priya", "Meena");
            mvc.perform(post(base + "/refresh"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.payload.body.rendered").value("Hi Meena, order 5531 is on its way. {{3}}"))
                    .andExpect(jsonPath("$.payload.body.segments[1].sampleSource").value("meta-example"));
            assertThat(metaCalls).hasSize(2);
            mvc.perform(get(base))
                    .andExpect(jsonPath("$.sampleModel.customerName").value("Meena"));
        });
    }

    @Test
    void withoutAWabaId_thePreviewIsThe160One() {
        runner().run(context -> {
            assertThat(context).hasNotFailed();
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
            String base = "/api/v1/admin/templates/whatsapp/order-shipped";
            String content = com.jayway.jsonpath.JsonPath.read(mvc.perform(get(base))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.sampleModel").isEmpty())
                    .andReturn().getResponse().getContentAsString(), "$.builtInContent");

            mvc.perform(post(base + "/preview").contentType(MediaType.APPLICATION_JSON).content(previewBody(content)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.text").value(content))
                    .andExpect(jsonPath("$.payload").value(nullValue()));
            assertThat(metaCalls).isEmpty();
        });
    }
}
