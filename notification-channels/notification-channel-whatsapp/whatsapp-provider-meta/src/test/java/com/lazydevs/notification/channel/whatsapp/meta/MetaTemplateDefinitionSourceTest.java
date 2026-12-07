package com.lazydevs.notification.channel.whatsapp.meta;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.ButtonType;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.Category;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.HeaderFormat;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.Status;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateLookup;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateLookup.Outcome;
import com.lazydevs.notification.channel.whatsapp.meta.MetaStubServer.StubResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DD-45: {@link MetaTemplateDefinitionSource} against a loopback Graph API stub: the request,
 * the mapping, pagination, every failure as a typed lookup, the cache and the token kept out
 * of logs and messages.
 */
class MetaTemplateDefinitionSourceTest {

    static final String WABA_ID = "200000000000002";
    private static final Instant NOW = Instant.parse("2026-12-06T10:15:30Z");

    private static final String APPROVED = """
            {"name":"order_shipped","language":"en","status":"APPROVED","category":"UTILITY",
             "quality_score":{"score":"GREEN","date":1733480000},"rejected_reason":"NONE",
             "components":[
              {"type":"HEADER","format":"TEXT","text":"Hi {{1}}","example":{"header_text":["Asha"]}},
              {"type":"BODY","text":"Dear {{1}}, order {{2}} has shipped.",
               "example":{"body_text":[["Priya","Arjun from Example Shop"]]}},
              {"type":"FOOTER","text":"Reply STOP to opt out"},
              {"type":"BUTTONS","buttons":[
                {"type":"URL","text":"Track","url":"https://shop.example/t/{{1}}",
                 "example":["https://shop.example/t/ABC123"]},
                {"type":"PHONE_NUMBER","text":"Call us","phone_number":"+15550100"},
                {"type":"QUICK_REPLY","text":"Thanks"},
                {"type":"COPY_CODE","text":"Copy code","example":["SAVE10"]},
                {"type":"OTP","text":"Autofill"}]}]}""";

    private final MetaStubServer stub = new MetaStubServer();
    private final AtomicLong nanos = new AtomicLong();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(MetaTemplateDefinitionSource.class);

    @BeforeEach
    void captureLogs() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
        stub.close();
    }

    private MetaTemplateConnection connection(String token, Duration timeout) {
        return new MetaTemplateConnection(stub.baseUri(), "v25.0", timeout, token, WABA_ID);
    }

    private MetaTemplateDefinitionSource source(MetaTemplateConnectionResolver resolver) {
        return new MetaTemplateDefinitionSource(null, resolver, Duration.ofMinutes(10), 100,
                Clock.fixed(NOW, ZoneOffset.UTC), nanos::get);
    }

    private MetaTemplateDefinitionSource source() {
        MetaTemplateConnection connection = connection(MetaStubServer.ACCESS_TOKEN, Duration.ofSeconds(5));
        return source(tenant -> Optional.of(connection));
    }

    static String page(String data, String after) {
        String paging = after == null ? "" : ",\"paging\":{\"cursors\":{\"before\":\"B\",\"after\":\"" + after
                + "\"},\"next\":\"https://elsewhere.example/v25.0/" + WABA_ID + "/message_templates?after=" + after
                + "\"}";
        return "{\"data\":[" + data + "]" + paging + "}";
    }

    private static String template(String name, String language, String status, String extra) {
        return "{\"name\":\"" + name + "\",\"language\":\"" + language + "\",\"status\":\"" + status
                + "\",\"category\":\"MARKETING\",\"components\":[{\"type\":\"BODY\",\"text\":\"Hello {{1}}\"}]"
                + extra + "}";
    }

    @Test
    void approved_readsTheTemplateWithOneAuthenticatedGet() {
        stub.enqueue(StubResponse.of(200, page(APPROVED, null)));

        WhatsAppTemplateLookup lookup = source().find("acme", "order_shipped", "en");

        assertThat(lookup.outcome()).isEqualTo(Outcome.FOUND);
        WhatsAppTemplateDefinition definition = lookup.definition();
        assertThat(definition.name()).isEqualTo("order_shipped");
        assertThat(definition.language()).isEqualTo("en");
        assertThat(definition.status()).isEqualTo(Status.APPROVED);
        assertThat(definition.category()).isEqualTo(Category.UTILITY);
        assertThat(definition.qualityRating()).isEqualTo("GREEN");
        assertThat(definition.reason()).as("NONE is no reason").isNull();
        assertThat(definition.fetchedAt()).isEqualTo(NOW);
        assertThat(definition.header())
                .isEqualTo(new WhatsAppTemplateDefinition.Header(HeaderFormat.TEXT, "Hi {{1}}", List.of("Asha")));
        assertThat(definition.body()).isEqualTo("Dear {{1}}, order {{2}} has shipped.");
        assertThat(definition.bodyExamples()).containsExactly("Priya", "Arjun from Example Shop");
        assertThat(definition.footer()).isEqualTo("Reply STOP to opt out");
        assertThat(definition.buttons()).containsExactly(
                new WhatsAppTemplateDefinition.Button(ButtonType.URL, "Track", "https://shop.example/t/{{1}}", null,
                        "ABC123"),
                new WhatsAppTemplateDefinition.Button(ButtonType.PHONE_NUMBER, "Call us", null, "+15550100"),
                new WhatsAppTemplateDefinition.Button(ButtonType.QUICK_REPLY, "Thanks", null, null),
                new WhatsAppTemplateDefinition.Button(ButtonType.COPY_CODE, "Copy code", null, null),
                new WhatsAppTemplateDefinition.Button(ButtonType.OTHER, "Autofill", null, null));

        assertThat(stub.requests()).singleElement().satisfies(request -> {
            assertThat(request.method()).isEqualTo("GET");
            assertThat(request.path()).isEqualTo("/v25.0/" + WABA_ID + "/message_templates");
            assertThat(request.authorization()).isEqualTo("Bearer " + MetaStubServer.ACCESS_TOKEN);
            assertThat(URLDecoder.decode(request.query(), StandardCharsets.UTF_8)).isEqualTo(
                    "name=order_shipped&fields=name,language,status,category,components,quality_score,rejected_reason");
        });
    }

    @Test
    void examples_absentOrInOtherShapesAreReadWithoutFailing() {
        String template = """
                {"name":"plain","language":"en","status":"APPROVED","category":"UTILITY","components":[
                  {"type":"HEADER","format":"IMAGE","example":{"header_handle":["https://cdn.example/h.png"]}},
                  {"type":"BODY","text":"Hi {{1}} and {{2}}","example":{"body_text":["Priya",7]}},
                  {"type":"BUTTONS","buttons":[
                    {"type":"URL","text":"Static","url":"https://shop.example/static"},
                    {"type":"URL","text":"Bare","url":"https://shop.example/t/{{1}}"},
                    {"type":"COPY_CODE","text":"Copy","example":["SAVE10"]}]}]}""";
        stub.enqueue(StubResponse.of(200, page(template, null)));

        WhatsAppTemplateDefinition definition = source().find("acme", "plain", "en").definition();

        assertThat(definition.header().examples()).as("a media handle is no text example").isEmpty();
        assertThat(definition.bodyExamples()).as("a flat list is read as the values").containsExactly("Priya", "7");
        assertThat(definition.buttons()).extracting(WhatsAppTemplateDefinition.Button::example)
                .containsExactly(null, null, null);

        stub.enqueue(StubResponse.of(200, page(template("bare", "en", "APPROVED", ""), null)));
        WhatsAppTemplateDefinition bare = source().find("acme", "bare", "en").definition();
        assertThat(bare.bodyExamples()).isEmpty();
        assertThat(bare.header()).isNull();
    }

    @Test
    void urlSuffixExample_isTheExampleWithoutTheUrlsStaticText() {
        ObjectMapper json = new ObjectMapper();
        String url = "https://shop.example/t/{{1}}";
        assertThat(MetaTemplateJson.urlSuffixExample(url, json.valueToTree(List.of("https://shop.example/t/ABC123"))))
                .isEqualTo("ABC123");
        assertThat(MetaTemplateJson.urlSuffixExample(url, json.valueToTree("https://shop.example/t/ABC123")))
                .as("a single string").isEqualTo("ABC123");
        assertThat(MetaTemplateJson.urlSuffixExample(url, json.valueToTree(List.of("ABC123"))))
                .as("an example that is the suffix itself").isEqualTo("ABC123");
        assertThat(MetaTemplateJson.urlSuffixExample("https://x.example/{{1}}?ref=wa",
                json.valueToTree(List.of("https://x.example/p42?ref=wa")))).as("static text after the suffix")
                .isEqualTo("p42");
        assertThat(MetaTemplateJson.urlSuffixExample(url, json.valueToTree(List.of("https://shop.example/t/"))))
                .as("nothing in place of the placeholder").isNull();
        assertThat(MetaTemplateJson.urlSuffixExample("https://shop.example/static",
                json.valueToTree(List.of("https://shop.example/static")))).as("no placeholder").isNull();
        assertThat(MetaTemplateJson.urlSuffixExample(url, json.valueToTree(List.of()))).isNull();
        assertThat(MetaTemplateJson.urlSuffixExample(url, MissingNode.getInstance())).isNull();
        assertThat(MetaTemplateJson.urlSuffixExample(null, json.valueToTree(List.of("x")))).isNull();
        assertThat(MetaTemplateJson.urlSuffixExample(url, null)).isNull();
    }

    @Test
    void picksTheExactNameAndLanguageAmongSimilarTemplates() {
        stub.enqueue(StubResponse.of(200, page(String.join(",",
                template("order_shipped_v2", "en", "APPROVED", ""),
                template("order_shipped", "en_US", "APPROVED", ""),
                template("order_shipped", "EN", "PENDING", "")), null)));

        WhatsAppTemplateLookup lookup = source().find(null, "order_shipped", "en");

        assertThat(lookup.definition().language()).isEqualTo("EN");
        assertThat(lookup.definition().status()).isEqualTo(Status.PENDING);
        assertThat(lookup.definition().category()).isEqualTo(Category.MARKETING);
        assertThat(lookup.definition().header()).isNull();
        assertThat(lookup.definition().buttons()).isEmpty();
    }

    @Test
    void paused_carriesAReasonFromTheQualityRating() {
        stub.enqueue(StubResponse.of(200, page(template("promo", "en", "PAUSED",
                ",\"quality_score\":{\"score\":\"RED\"},\"rejected_reason\":\"NONE\""), null)));

        WhatsAppTemplateDefinition definition = source().find(null, "promo", "en").definition();

        assertThat(definition.status()).isEqualTo(Status.PAUSED);
        assertThat(definition.qualityRating()).isEqualTo("RED");
        assertThat(definition.reason()).isEqualTo("Paused by Meta; quality rating RED");
    }

    @Test
    void rejected_carriesMetasReason_andUnknownStatusesAreUnknown() {
        stub.enqueue(StubResponse.of(200, page(String.join(",",
                template("promo", "en", "REJECTED", ",\"rejected_reason\":\"INVALID_FORMAT\""),
                template("legacy", "en", "IN_APPEAL", "")), null)));
        stub.enqueue(StubResponse.of(200, page(template("legacy", "en", "IN_APPEAL", ""), null)));
        MetaTemplateDefinitionSource source = source();

        WhatsAppTemplateDefinition rejected = source.find(null, "promo", "en").definition();
        assertThat(rejected.status()).isEqualTo(Status.REJECTED);
        assertThat(rejected.reason()).isEqualTo("INVALID_FORMAT");
        assertThat(rejected.qualityRating()).isNull();

        WhatsAppTemplateDefinition appeal = source.find(null, "legacy", "en").definition();
        assertThat(appeal.status()).isEqualTo(Status.UNKNOWN);
        assertThat(appeal.reason()).isNull();
    }

    @Test
    void notFound_isTypedAndCached() {
        stub.enqueue(StubResponse.of(200, page(template("order_shipped", "de", "APPROVED", ""), null)));
        MetaTemplateDefinitionSource source = source();

        WhatsAppTemplateLookup lookup = source.find(null, "order_shipped", "en");

        assertThat(lookup.outcome()).isEqualTo(Outcome.NOT_FOUND);
        assertThat(lookup.message()).contains("order_shipped").contains("'en'").contains(WABA_ID);
        assertThat(source.find(null, "order_shipped", "en")).isEqualTo(lookup);
        assertThat(stub.requests()).hasSize(1);
    }

    @Test
    void paginated_followsTheCursorOnTheConfiguredHostOnly() {
        stub.enqueue(StubResponse.of(200, page(template("order_shipped", "de", "APPROVED", ""), "CURSOR+1")),
                StubResponse.of(200, page(template("order_shipped", "fr", "APPROVED", ""), "CURSOR2")),
                StubResponse.of(200, page(APPROVED, null)));

        WhatsAppTemplateLookup lookup = source().find(null, "order_shipped", "en");

        assertThat(lookup.outcome()).isEqualTo(Outcome.FOUND);
        assertThat(stub.requests()).hasSize(3);
        assertThat(stub.requests().get(1).query()).endsWith("&after=CURSOR%2B1");
        assertThat(stub.requests().get(2).query()).endsWith("&after=CURSOR2");
        assertThat(stub.requests()).allSatisfy(request -> {
            assertThat(request.path()).isEqualTo("/v25.0/" + WABA_ID + "/message_templates");
            assertThat(request.query()).startsWith("name=order_shipped&fields=");
        });
    }

    @Test
    void paginated_stopsAfterThePageLimit() {
        for (int i = 0; i < MetaTemplateDefinitionSource.MAX_PAGES; i++) {
            stub.enqueue(StubResponse.of(200, page(template("order_shipped", "de", "APPROVED", ""), "C" + i)));
        }

        WhatsAppTemplateLookup lookup = source().find(null, "order_shipped", "en");

        assertThat(lookup.outcome()).isEqualTo(Outcome.UNAVAILABLE);
        assertThat(lookup.message()).contains("more than " + MetaTemplateDefinitionSource.MAX_PAGES + " pages");
        assertThat(stub.requests()).hasSize(MetaTemplateDefinitionSource.MAX_PAGES);
    }

    @Test
    void unauthorized_isUnavailableWithMetasMessage_notCached_andTheTokenStaysOutOfLogs() {
        String token = "wrong-token-do-not-log";
        MetaTemplateConnection connection = connection(token, Duration.ofSeconds(5));
        MetaTemplateDefinitionSource source = source(tenant -> Optional.of(connection));

        WhatsAppTemplateLookup lookup = source.find(null, "order_shipped", "en");
        source.find(null, "order_shipped", "en");

        assertThat(lookup.outcome()).isEqualTo(Outcome.UNAVAILABLE);
        assertThat(lookup.message()).isEqualTo("Meta answered HTTP 401 (code 190): Invalid OAuth access token.");
        assertThat(stub.requests()).as("UNAVAILABLE is not cached").hasSize(2);
        assertThat(logs.list).isNotEmpty().noneSatisfy(event ->
                assertThat(event.getFormattedMessage()).contains(token));
        assertThat(connection.toString()).doesNotContain(token).contains("(hidden)");
    }

    @Test
    void serverError_isUnavailable() {
        stub.enqueue(StubResponse.of(500, MetaStubServer.graphError(2, "Service temporarily unavailable")));

        WhatsAppTemplateLookup lookup = source().find(null, "order_shipped", "en");

        assertThat(lookup.outcome()).isEqualTo(Outcome.UNAVAILABLE);
        assertThat(lookup.message()).isEqualTo("Meta answered HTTP 500 (code 2): Service temporarily unavailable");
    }

    @Test
    void anEchoedTokenIsScrubbed() {
        stub.enqueue(StubResponse.of(400, MetaStubServer.graphError(100,
                "Bad token " + MetaStubServer.ACCESS_TOKEN)));

        WhatsAppTemplateLookup lookup = source().find(null, "order_shipped", "en");

        assertThat(lookup.message()).doesNotContain(MetaStubServer.ACCESS_TOKEN).contains("Bad token (hidden)");
        assertThat(MetaTemplateDefinitionSource.scrub("x".repeat(400), "t")).hasSize(303);
        assertThat(MetaTemplateDefinitionSource.scrub("short t", "t")).as("not a real token").isEqualTo("short t");
    }

    @Test
    void timeout_isUnavailableWithinTheConnectionTimeout() {
        stub.enqueue(StubResponse.of(200, page(APPROVED, null)).after(Duration.ofSeconds(10)));
        MetaTemplateConnection connection = connection(MetaStubServer.ACCESS_TOKEN, Duration.ofMillis(300));
        MetaTemplateDefinitionSource source = new MetaTemplateDefinitionSource(null,
                tenant -> Optional.of(connection), Duration.ofMinutes(10), 100);

        long started = System.nanoTime();
        WhatsAppTemplateLookup lookup = source.find(null, "order_shipped", "en");
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(lookup.outcome()).isEqualTo(Outcome.UNAVAILABLE);
        assertThat(lookup.message()).satisfiesAnyOf(
                message -> assertThat(message).startsWith("Meta could not be reached: HttpTimeoutException"),
                message -> assertThat(message).isEqualTo("Meta did not answer within PT0.3S"));
        assertThat(elapsedMillis).isLessThan(5_000);
    }

    @Test
    void aTransportThatKeepsReadingIsAbandonedAtTheDeadline() {
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch never = new CountDownLatch(1);
        MetaHttpTransport stalled = request -> {
            try {
                // Stands for a body that never finishes arriving.
                boolean released = never.await(30, TimeUnit.SECONDS);
                assertThat(released).isFalse();
            } catch (InterruptedException _) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
            }
            throw MetaTransportException.afterSend("stalled", null);
        };
        MetaTemplateConnection connection = connection(MetaStubServer.ACCESS_TOKEN, Duration.ofMillis(200));
        MetaTemplateDefinitionSource source = new MetaTemplateDefinitionSource(stalled,
                tenant -> Optional.of(connection), Duration.ofMinutes(10), 100);

        long started = System.nanoTime();
        WhatsAppTemplateLookup lookup = source.find(null, "order_shipped", "en");

        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(5_000);
        assertThat(lookup.outcome()).isEqualTo(Outcome.UNAVAILABLE);
        assertThat(lookup.message()).isEqualTo("Meta did not answer within PT0.2S");
        assertThat(awaitQuietly(interrupted)).as("the abandoned exchange is interrupted").isTrue();
    }

    @Test
    void aLookupThatStartedBeforeARefreshNeverWritesItsOlderAnswerBack() throws Exception {
        CountDownLatch firstRequestStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicLong calls = new AtomicLong();
        String old = page(template("order_shipped", "en", "PENDING", ""), null);
        String fresh = page(template("order_shipped", "en", "APPROVED", ""), null);
        MetaHttpTransport transport = request -> {
            if (calls.incrementAndGet() == 1) {
                firstRequestStarted.countDown();
                awaitQuietly(releaseFirst);
                return new MetaHttpResponse(200, Map.of(), old.getBytes(StandardCharsets.UTF_8));
            }
            return new MetaHttpResponse(200, Map.of(), fresh.getBytes(StandardCharsets.UTF_8));
        };
        MetaTemplateConnection connection = connection(MetaStubServer.ACCESS_TOKEN, Duration.ofSeconds(10));
        MetaTemplateDefinitionSource source = new MetaTemplateDefinitionSource(transport,
                tenant -> Optional.of(connection), Duration.ofMinutes(10), 100, Clock.fixed(NOW, ZoneOffset.UTC),
                nanos::get);

        CompletableFuture<WhatsAppTemplateLookup> slow = CompletableFuture.supplyAsync(
                () -> source.find(null, "order_shipped", "en"));
        assertThat(firstRequestStarted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(source.refresh(null, "order_shipped", "en").definition().status()).isEqualTo(Status.APPROVED);
        releaseFirst.countDown();
        assertThat(slow.get(5, TimeUnit.SECONDS).definition().status()).isEqualTo(Status.PENDING);

        assertThat(source.find(null, "order_shipped", "en").definition().status())
                .as("the refreshed answer stays cached").isEqualTo(Status.APPROVED);
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void aResolverReturningNullIsUnavailable() {
        WhatsAppTemplateLookup lookup = source(tenant -> null).find(null, "order_shipped", "en");

        assertThat(lookup.outcome()).isEqualTo(Outcome.UNAVAILABLE);
        assertThat(lookup.message()).contains("NullPointerException");
    }

    private static boolean awaitQuietly(CountDownLatch latch) {
        try {
            return latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Test
    void connectionRefused_isUnavailable() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }
        MetaTemplateConnection closed = new MetaTemplateConnection(URI.create("http://127.0.0.1:" + port), "v25.0",
                Duration.ofSeconds(2), "t", WABA_ID);

        WhatsAppTemplateLookup lookup = source(tenant -> Optional.of(closed)).find(null, "order_shipped", "en");

        assertThat(lookup.outcome()).isEqualTo(Outcome.UNAVAILABLE);
        assertThat(lookup.message()).startsWith("Meta could not be reached");
    }

    @Test
    void anAnswerThatIsNotATemplateListIsUnavailable() {
        stub.enqueue(StubResponse.of(200, "<html>proxy</html>"), StubResponse.of(200, "{\"data\":{}}"));
        MetaTemplateDefinitionSource source = source();

        assertThat(source.find(null, "order_shipped", "en").message())
                .isEqualTo("Meta answered HTTP 200 without a list of templates");
        assertThat(source.find(null, "order_shipped", "en").outcome()).isEqualTo(Outcome.UNAVAILABLE);
    }

    @Test
    void notConnected_asksNothing_andAFailingResolverIsUnavailable() {
        WhatsAppTemplateLookup notConnected = source(tenant -> Optional.empty()).find("acme", "order_shipped", "en");
        assertThat(notConnected.outcome()).isEqualTo(Outcome.NOT_CONNECTED);
        assertThat(notConnected.message()).contains("waba-id");

        WhatsAppTemplateLookup failing = source(tenant -> {
            throw new IllegalStateException("vault down, token=secret");
        }).find("acme", "order_shipped", "en");
        assertThat(failing.outcome()).isEqualTo(Outcome.UNAVAILABLE);
        assertThat(failing.message()).contains("IllegalStateException").doesNotContain("secret");

        assertThat(source().find(null, " ", "en").outcome()).isEqualTo(Outcome.NOT_FOUND);
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void cache_expiresAfterTheTtl_andRefreshAndEvictAskAgain() {
        for (int i = 0; i < 5; i++) {
            stub.enqueue(StubResponse.of(200, page(APPROVED, null)));
        }
        MetaTemplateDefinitionSource source = source();

        source.find("acme", "order_shipped", "en");
        source.find("globex", "order_shipped", "EN");
        assertThat(stub.requests()).as("tenants on one account share the entry; language case-insensitive")
                .hasSize(1);

        nanos.addAndGet(Duration.ofMinutes(9).toNanos());
        source.find(null, "order_shipped", "en");
        assertThat(stub.requests()).hasSize(1);
        nanos.addAndGet(Duration.ofMinutes(2).toNanos());
        source.find(null, "order_shipped", "en");
        assertThat(stub.requests()).as("expired after 10 minutes").hasSize(2);

        assertThat(source.refresh(null, "order_shipped", "en").outcome()).isEqualTo(Outcome.FOUND);
        assertThat(stub.requests()).hasSize(3);
        source.evict(null, "order_shipped", "en");
        source.find(null, "order_shipped", "en");
        assertThat(stub.requests()).hasSize(4);
        source.evictAll();
        source.find(null, "order_shipped", "en");
        assertThat(stub.requests()).hasSize(5);
    }

    @Test
    void constructorAndConnectionValidateTheirArguments() {
        MetaTemplateConnectionResolver none = tenant -> Optional.empty();
        Duration minute = Duration.ofMinutes(1);
        assertThatThrownBy(() -> new MetaTemplateDefinitionSource(null, none, Duration.ZERO, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MetaTemplateDefinitionSource(null, none, minute, 0))
                .isInstanceOf(IllegalArgumentException.class);
        URI base = stub.baseUri();
        Duration second = Duration.ofSeconds(1);
        assertThatThrownBy(() -> new MetaTemplateConnection(base, "v25.0", second, "t", "12/../34"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("numeric");
        assertThatThrownBy(() -> new MetaTemplateConnection(base, "v25.0", second, " ", WABA_ID))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MetaTemplateConnection(base, "v25.0", Duration.ZERO, "t", WABA_ID))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(MetaTemplateConnection.of(MetaSettings.defaults(), "t", " 12 ").templatesUri())
                .isEqualTo(URI.create("https://graph.facebook.com/v25.0/12/message_templates"));
    }
}
