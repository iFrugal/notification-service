package com.lazydevs.notification.channel.whatsapp;

import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.ButtonType;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.Category;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.HeaderFormat;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.Status;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateLookup.Outcome;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplatePreview.Segment;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplatePreview.VariableCheck;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DD-45: a binding previewed against its approved template: segments, sample values, URL
 * suffixes and the variable check.
 */
class WhatsAppTemplatePreviewTest {

    private static final Instant FETCHED = Instant.parse("2026-12-06T10:15:30Z");

    private static WhatsAppTemplateDefinition definition(WhatsAppTemplateDefinition.Header header, String body,
                                                         String footer,
                                                         List<WhatsAppTemplateDefinition.Button> buttons) {
        return new WhatsAppTemplateDefinition("order_shipped", "en", Status.APPROVED, Category.UTILITY, "GREEN",
                null, header, body, footer, buttons, FETCHED);
    }

    private static final WhatsAppTemplateBinding ORDER = new WhatsAppTemplateBinding("order_shipped", "en",
            List.of("customerName"), List.of("customerName", "orderNumber"),
            List.of(new WhatsAppTemplateBinding.Button(0, "url", "trackingToken")));

    private static final WhatsAppTemplateDefinition APPROVED = definition(
            new WhatsAppTemplateDefinition.Header(HeaderFormat.TEXT, "Hi {{1}}"),
            "Dear {{1}}, order {{2}} has shipped.", "Reply STOP to opt out",
            List.of(new WhatsAppTemplateDefinition.Button(ButtonType.URL, "Track", "https://shop.example/t/{{1}}",
                            null),
                    new WhatsAppTemplateDefinition.Button(ButtonType.PHONE_NUMBER, "Call us", null, "+15550100"),
                    new WhatsAppTemplateDefinition.Button(ButtonType.QUICK_REPLY, "Thanks", null, null)));

    private static final Map<String, Object> MODEL = Map.of("customerName", "Asha", "orderNumber", 1042,
            "trackingToken", "ABC123");

    @Test
    void segmentsTheHeaderBodyAndFooterWithTheSampleValues() {
        WhatsAppTemplatePreview preview = WhatsAppTemplatePreview.of(ORDER, WhatsAppTemplateLookup.found(APPROVED),
                MODEL);

        assertThat(preview.channel()).isEqualTo("whatsapp");
        assertThat(preview.lookup()).isEqualTo(Outcome.FOUND);
        assertThat(preview.message()).isNull();
        assertThat(preview.definition()).isEqualTo(new WhatsAppTemplatePreview.Definition(Status.APPROVED,
                Category.UTILITY, "GREEN", null, FETCHED));

        assertThat(preview.header().format()).isEqualTo("TEXT");
        assertThat(preview.header().raw()).isEqualTo("Hi {{1}}");
        assertThat(preview.header().rendered()).isEqualTo("Hi Asha");
        assertThat(preview.header().segments()).containsExactly(
                new Segment("text", "Hi ", null, null, null, null),
                new Segment("variable", "Asha", 1, "{{1}}", "customerName", "Asha", null, "model"));

        assertThat(preview.body().format()).isNull();
        assertThat(preview.body().raw()).isEqualTo("Dear {{1}}, order {{2}} has shipped.");
        assertThat(preview.body().rendered()).isEqualTo("Dear Asha, order 1042 has shipped.");
        assertThat(preview.body().segments()).extracting(Segment::type)
                .containsExactly("text", "variable", "text", "variable", "text");
        assertThat(preview.body().segments().get(3))
                .isEqualTo(new Segment("variable", "1042", 2, "{{2}}", "orderNumber", "1042", null, "model"));

        assertThat(preview.footer().rendered()).isEqualTo("Reply STOP to opt out");
        assertThat(preview.footer().segments()).singleElement()
                .isEqualTo(new Segment("text", "Reply STOP to opt out", null, null, null, null));

        assertThat(preview.variables().ok()).isTrue();
    }

    @Test
    void resolvesTheUrlButtonSuffixFromTheBindingButtonVariable() {
        WhatsAppTemplatePreview preview = WhatsAppTemplatePreview.of(ORDER, WhatsAppTemplateLookup.found(APPROVED),
                MODEL);

        assertThat(preview.buttons()).hasSize(3);
        WhatsAppTemplatePreview.ButtonPreview track = preview.buttons().getFirst();
        assertThat(track.index()).isZero();
        assertThat(track.type()).isEqualTo(ButtonType.URL);
        assertThat(track.text()).isEqualTo("Track");
        assertThat(track.url()).isEqualTo("https://shop.example/t/{{1}}");
        assertThat(track.resolvedUrl()).isEqualTo("https://shop.example/t/ABC123");
        assertThat(track.variable()).isEqualTo("trackingToken");
        assertThat(track.value()).isEqualTo("ABC123");
        assertThat(track.urlSegments()).containsExactly(
                new Segment("text", "https://shop.example/t/", null, null, null, null),
                new Segment("variable", "ABC123", 1, "{{1}}", "trackingToken", "ABC123", null, "model"));

        WhatsAppTemplatePreview.ButtonPreview call = preview.buttons().get(1);
        assertThat(call.type()).isEqualTo(ButtonType.PHONE_NUMBER);
        assertThat(call.phoneNumber()).isEqualTo("+15550100");
        assertThat(call.url()).isNull();
        assertThat(call.resolvedUrl()).isNull();
        assertThat(preview.buttons().get(2).type()).isEqualTo(ButtonType.QUICK_REPLY);

        assertThat(preview.variables().buttons()).singleElement()
                .isEqualTo(new VariableCheck("button", 0, 1, 1, true, List.of(), List.of()));
    }

    @Test
    void withoutASampleValueThePlaceholderAndTheApprovedUrlStay() {
        WhatsAppTemplatePreview preview = WhatsAppTemplatePreview.of(ORDER, WhatsAppTemplateLookup.found(APPROVED),
                Map.of("customerName", ""));

        assertThat(preview.header().rendered()).isEqualTo("Hi {{1}}");
        assertThat(preview.header().segments().get(1))
                .isEqualTo(new Segment("variable", "{{1}}", 1, "{{1}}", "customerName", ""));
        assertThat(preview.body().segments().get(3))
                .isEqualTo(new Segment("variable", "{{2}}", 2, "{{2}}", "orderNumber", null));
        assertThat(preview.buttons().getFirst().resolvedUrl())
                .as("the URL is always returned").isEqualTo("https://shop.example/t/{{1}}");
        assertThat(WhatsAppTemplatePreview.of(ORDER, WhatsAppTemplateLookup.found(APPROVED), null).body().rendered())
                .isEqualTo("Dear {{1}}, order {{2}} has shipped.");
    }

    @Test
    void reportsTheMissingPlaceholderWhenTheBindingHasOneVariableTooFew() {
        WhatsAppTemplateBinding six = new WhatsAppTemplateBinding("profile_update", "en", List.of(),
                List.of("a", "b", "c", "d", "e", "f"), List.of());
        WhatsAppTemplateDefinition seven = definition(null,
                "{{1}} {{2}} {{3}} {{4}} {{5}} {{6}} and {{7}}", null, List.of());

        WhatsAppTemplatePreview preview = WhatsAppTemplatePreview.of(six, WhatsAppTemplateLookup.found(seven),
                Map.of("a", "1"));

        assertThat(preview.variables().ok()).isFalse();
        assertThat(preview.variables().body())
                .isEqualTo(new VariableCheck("body", null, 6, 7, false, List.of("{{7}}"), List.of()));
        assertThat(preview.variables().header())
                .isEqualTo(new VariableCheck("header", null, 0, 0, true, List.of(), List.of()));
        assertThat(preview.body().segments().getLast())
                .isEqualTo(new Segment("variable", "{{7}}", 7, "{{7}}", null, null));
        assertThat(preview.header()).isNull();
    }

    @Test
    void reportsUnusedBindingVariablesAndNamedPlaceholders() {
        WhatsAppTemplateBinding binding = new WhatsAppTemplateBinding("promo", "en", List.of("extra"),
                List.of("first", "second"),
                List.of(new WhatsAppTemplateBinding.Button(0, "url", "token"),
                        new WhatsAppTemplateBinding.Button(3, "quick_reply", "payload")));
        WhatsAppTemplateDefinition definition = definition(
                new WhatsAppTemplateDefinition.Header(HeaderFormat.IMAGE, null),
                "Hello {{first_name}} and {{1}}", null,
                List.of(new WhatsAppTemplateDefinition.Button(ButtonType.URL, "Open", "https://x.example/static",
                        null)));

        WhatsAppTemplatePreview preview = WhatsAppTemplatePreview.of(binding, WhatsAppTemplateLookup.found(definition),
                Map.of());

        assertThat(preview.header()).isEqualTo(new WhatsAppTemplatePreview.Part("IMAGE", null, null, List.of()));
        assertThat(preview.variables().header())
                .isEqualTo(new VariableCheck("header", null, 1, 0, false, List.of(), List.of("extra")));
        assertThat(preview.variables().body())
                .isEqualTo(new VariableCheck("body", null, 2, 2, false, List.of("{{first_name}}"), List.of("second")));
        assertThat(preview.body().segments().get(1))
                .isEqualTo(new Segment("variable", "{{first_name}}", null, "{{first_name}}", null, null));
        assertThat(preview.variables().buttons()).containsExactly(
                new VariableCheck("button", 0, 1, 0, false, List.of(), List.of("token")),
                new VariableCheck("button", 3, 1, 0, false, List.of(), List.of("payload")));
        assertThat(preview.buttons().getFirst().resolvedUrl()).isEqualTo("https://x.example/static");
    }

    @Test
    void aUrlButtonWithASuffixButNoBindingButtonIsMissingItsValue() {
        WhatsAppTemplateBinding noButtons = new WhatsAppTemplateBinding("order_shipped", "en",
                List.of("customerName"), List.of("customerName", "orderNumber"), List.of());

        WhatsAppTemplatePreview preview = WhatsAppTemplatePreview.of(noButtons,
                WhatsAppTemplateLookup.found(APPROVED), MODEL);

        assertThat(preview.variables().buttons()).singleElement()
                .isEqualTo(new VariableCheck("button", 0, 0, 1, false, List.of("{{1}}"), List.of()));
        assertThat(preview.buttons().getFirst().resolvedUrl()).isEqualTo("https://shop.example/t/{{1}}");
        assertThat(preview.variables().ok()).isFalse();
    }

    @Test
    void onlyAUrlBindingFillsAUrlButton() {
        WhatsAppTemplateBinding quickReplyAtUrl = new WhatsAppTemplateBinding("order_shipped", "en",
                List.of("customerName"), List.of("customerName", "orderNumber"),
                List.of(new WhatsAppTemplateBinding.Button(0, "quick_reply", "trackingToken")));

        WhatsAppTemplatePreview preview = WhatsAppTemplatePreview.of(quickReplyAtUrl,
                WhatsAppTemplateLookup.found(APPROVED), MODEL);

        WhatsAppTemplatePreview.ButtonPreview track = preview.buttons().getFirst();
        assertThat(track.variable()).isNull();
        assertThat(track.resolvedUrl()).isEqualTo("https://shop.example/t/{{1}}");
        assertThat(preview.variables().buttons()).singleElement()
                .isEqualTo(new VariableCheck("button", 0, 1, 1, false, List.of("{{1}}"), List.of("trackingToken")));
        assertThat(preview.variables().ok()).isFalse();
    }

    /** The provider's examples: header {{1}}, body {{1}} and {{2}}, the URL suffix. */
    private static final WhatsAppTemplateDefinition WITH_EXAMPLES = new WhatsAppTemplateDefinition("order_shipped",
            "en", Status.APPROVED, Category.UTILITY, "GREEN", null,
            new WhatsAppTemplateDefinition.Header(HeaderFormat.TEXT, "Hi {{1}}", List.of("Priya")),
            "Dear {{1}}, order {{2}} has shipped.", List.of("Priya", "Arjun from Example Shop"),
            "Reply STOP to opt out",
            List.of(new WhatsAppTemplateDefinition.Button(ButtonType.URL, "Track", "https://shop.example/t/{{1}}",
                    null, "XYZ789")),
            FETCHED);

    @Test
    void withoutAModelTheProvidersExamplesFillThePlaceholders() {
        for (Map<String, Object> model : List.<Map<String, Object>>of(Map.of(),
                Map.of("customerName", "", "orderNumber", "", "trackingToken", ""))) {
            WhatsAppTemplatePreview preview = WhatsAppTemplatePreview.of(ORDER,
                    WhatsAppTemplateLookup.found(WITH_EXAMPLES), model);

            assertThat(preview.header().rendered()).isEqualTo("Hi Priya");
            assertThat(preview.body().rendered()).isEqualTo("Dear Priya, order Arjun from Example Shop has shipped.");
            assertThat(preview.body().segments().get(1)).isEqualTo(new Segment("variable", "Priya", 1, "{{1}}",
                    "customerName", "Priya", "Priya", WhatsAppTemplatePreview.SAMPLE_SOURCE_META_EXAMPLE));
            WhatsAppTemplatePreview.ButtonPreview track = preview.buttons().getFirst();
            assertThat(track.resolvedUrl()).isEqualTo("https://shop.example/t/XYZ789");
            assertThat(track.value()).isEqualTo("XYZ789");
            assertThat(track.example()).isEqualTo("XYZ789");
            assertThat(track.sampleSource()).isEqualTo("meta-example");
            assertThat(track.urlSegments().getLast()).isEqualTo(new Segment("variable", "XYZ789", 1, "{{1}}",
                    "trackingToken", "XYZ789", "XYZ789", "meta-example"));
            assertThat(preview.variables().ok()).as("examples do not change the variable check").isTrue();
        }
    }

    @Test
    void aModelValueWinsOverTheProvidersExample() {
        WhatsAppTemplatePreview preview = WhatsAppTemplatePreview.of(ORDER,
                WhatsAppTemplateLookup.found(WITH_EXAMPLES), MODEL);

        assertThat(preview.body().rendered()).isEqualTo("Dear Asha, order 1042 has shipped.");
        assertThat(preview.body().segments().get(1)).isEqualTo(new Segment("variable", "Asha", 1, "{{1}}",
                "customerName", "Asha", "Priya", WhatsAppTemplatePreview.SAMPLE_SOURCE_MODEL));
        WhatsAppTemplatePreview.ButtonPreview track = preview.buttons().getFirst();
        assertThat(track.resolvedUrl()).isEqualTo("https://shop.example/t/ABC123");
        assertThat(track.example()).isEqualTo("XYZ789");
        assertThat(track.sampleSource()).isEqualTo("model");
    }

    @Test
    void aPlaceholderWithoutABindingVariableStaysVisibleNextToItsExample() {
        WhatsAppTemplateBinding one = new WhatsAppTemplateBinding("order_shipped", "en", List.of(),
                List.of("customerName"), List.of());

        WhatsAppTemplatePreview preview = WhatsAppTemplatePreview.of(one,
                WhatsAppTemplateLookup.found(WITH_EXAMPLES), Map.of());

        assertThat(preview.body().rendered()).isEqualTo("Dear Priya, order {{2}} has shipped.");
        assertThat(preview.body().segments().get(3)).isEqualTo(new Segment("variable", "{{2}}", 2, "{{2}}", null,
                null, "Arjun from Example Shop", null));
        assertThat(preview.header().rendered()).as("the header has no binding variable").isEqualTo("Hi {{1}}");
        WhatsAppTemplatePreview.ButtonPreview track = preview.buttons().getFirst();
        assertThat(track.resolvedUrl()).isEqualTo("https://shop.example/t/{{1}}");
        assertThat(track.value()).isNull();
        assertThat(track.example()).isEqualTo("XYZ789");
        assertThat(track.sampleSource()).isNull();
        assertThat(preview.variables().body().missing()).containsExactly("{{2}}");
    }

    @Test
    void moreBindingVariablesThanExamplesLeaveTheRestAsPlaceholders() {
        WhatsAppTemplateDefinition oneExample = new WhatsAppTemplateDefinition("order_shipped", "en",
                Status.APPROVED, Category.UTILITY, null, null, null, "Dear {{1}}, order {{2}} has shipped.",
                List.of("Priya"), null, List.of(), FETCHED);

        WhatsAppTemplatePreview preview = WhatsAppTemplatePreview.of(ORDER, WhatsAppTemplateLookup.found(oneExample),
                null);

        assertThat(preview.body().rendered()).isEqualTo("Dear Priya, order {{2}} has shipped.");
        assertThat(preview.body().segments().get(3))
                .isEqualTo(new Segment("variable", "{{2}}", 2, "{{2}}", "orderNumber", null));
    }

    @Test
    void withoutADefinitionOnlyTheLookupIsReported() {
        for (WhatsAppTemplateLookup lookup : List.of(WhatsAppTemplateLookup.notFound("no such template"),
                WhatsAppTemplateLookup.unavailable("Meta answered HTTP 500"),
                WhatsAppTemplateLookup.notConnected("not connected"))) {
            WhatsAppTemplatePreview preview = WhatsAppTemplatePreview.of(ORDER, lookup, MODEL);

            assertThat(preview.lookup()).isEqualTo(lookup.outcome());
            assertThat(preview.message()).isEqualTo(lookup.message());
            assertThat(preview.name()).isEqualTo("order_shipped");
            assertThat(preview.language()).isEqualTo("en");
            assertThat(preview.definition()).isNull();
            assertThat(preview.header()).isNull();
            assertThat(preview.body()).isNull();
            assertThat(preview.footer()).isNull();
            assertThat(preview.buttons()).isEmpty();
            assertThat(preview.variables()).isNull();
        }
    }

    @Test
    void lookupAndDefinitionValidateTheirArguments() {
        assertThatThrownBy(() -> new WhatsAppTemplateLookup(Outcome.FOUND, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WhatsAppTemplateLookup(Outcome.NOT_FOUND, APPROVED, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(Status.of("paused")).isEqualTo(Status.PAUSED);
        assertThat(Status.of("IN_APPEAL")).isEqualTo(Status.UNKNOWN);
        assertThat(Status.of(null)).isEqualTo(Status.UNKNOWN);
        assertThat(Category.of("marketing")).isEqualTo(Category.MARKETING);
        assertThat(ButtonType.of("OTP")).isEqualTo(ButtonType.OTHER);
        assertThat(HeaderFormat.of("document")).isEqualTo(HeaderFormat.DOCUMENT);
        WhatsAppTemplateDefinition defaults = new WhatsAppTemplateDefinition("n", "en", null, null, null, null, null,
                null, null, null, FETCHED);
        assertThat(defaults.status()).isEqualTo(Status.UNKNOWN);
        assertThat(defaults.category()).isEqualTo(Category.UNKNOWN);
        assertThat(defaults.buttons()).isEmpty();
        assertThat(defaults.bodyExamples()).isEmpty();
        assertThat(new WhatsAppTemplateDefinition.Header(HeaderFormat.TEXT, "Hi").examples()).isEmpty();
        assertThat(new WhatsAppTemplateDefinition.Header(HeaderFormat.TEXT, "Hi {{1}}", null).examples()).isEmpty();
        assertThat(new WhatsAppTemplateDefinition.Button(ButtonType.URL, "Open", "https://x.example/{{1}}", null)
                .example()).isNull();
        assertThat(new Segment("text", "x", null, null, null, null).sampleSource()).isNull();
    }
}
