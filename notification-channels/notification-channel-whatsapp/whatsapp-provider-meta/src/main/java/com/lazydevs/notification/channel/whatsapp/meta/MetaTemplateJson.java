package com.lazydevs.notification.channel.whatsapp.meta;

import com.fasterxml.jackson.databind.JsonNode;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.ButtonType;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.Category;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.HeaderFormat;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.Status;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Maps a Graph API message template object onto a {@link WhatsAppTemplateDefinition} (DD-45).
 * Kept apart from the HTTP calls so a submit side can map the other way in the same place.
 */
final class MetaTemplateJson {

    /**
     * The fields requested; all are documented on the message template object. {@code components}
     * brings each component's {@code example} with it, so the examples need no field of their own.
     */
    static final String FIELDS = "name,language,status,category,components,quality_score,rejected_reason";

    private static final String EXAMPLE = "example";

    /** The dynamic part of a URL button, {@code {{1}}}. */
    private static final Pattern URL_PLACEHOLDER = Pattern.compile("\\{\\{\\s*\\w+\\s*}}");

    private MetaTemplateJson() {
    }

    /** Whether {@code node} is the template {@code name} in {@code language} (language case-insensitive). */
    static boolean matches(JsonNode node, String name, String language) {
        String nodeName = MetaJson.text(node, "name");
        String nodeLanguage = MetaJson.text(node, "language");
        return nodeName != null && nodeLanguage != null && nodeName.equals(name)
                && nodeLanguage.equalsIgnoreCase(language);
    }

    static WhatsAppTemplateDefinition definition(JsonNode node, Instant fetchedAt) {
        Objects.requireNonNull(node, "node");
        Status status = Status.of(MetaJson.text(node, "status"));
        String quality = qualityRating(node.get("quality_score"));
        WhatsAppTemplateDefinition.Header header = null;
        String body = null;
        List<String> bodyExamples = List.of();
        String footer = null;
        List<WhatsAppTemplateDefinition.Button> buttons = new ArrayList<>();
        for (JsonNode component : node.path("components")) {
            String type = upper(MetaJson.text(component, "type"));
            switch (type) {
                case "HEADER" -> header = new WhatsAppTemplateDefinition.Header(
                        HeaderFormat.of(MetaJson.text(component, "format")), MetaJson.text(component, "text"),
                        strings(component.path(EXAMPLE).path("header_text")));
                case "BODY" -> {
                    body = MetaJson.text(component, "text");
                    bodyExamples = bodyExamples(component.path(EXAMPLE).path("body_text"));
                }
                case "FOOTER" -> footer = MetaJson.text(component, "text");
                case "BUTTONS" -> component.path("buttons").forEach(button -> buttons.add(button(button)));
                default -> {
                    // Other components (carousel, limited-time offer) are not previewed.
                }
            }
        }
        return new WhatsAppTemplateDefinition(MetaJson.text(node, "name"), MetaJson.text(node, "language"), status,
                Category.of(MetaJson.text(node, "category")), quality,
                reason(status, MetaJson.text(node, "rejected_reason"), quality), header, body, bodyExamples, footer,
                buttons, fetchedAt);
    }

    private static WhatsAppTemplateDefinition.Button button(JsonNode button) {
        ButtonType type = ButtonType.of(MetaJson.text(button, "type"));
        String url = MetaJson.text(button, "url");
        // MetaJson.text is null-safe; the example is read the same way.
        JsonNode exampleNode = button == null ? null : button.get(EXAMPLE);
        String example = type == ButtonType.URL ? urlSuffixExample(url, exampleNode) : null;
        return new WhatsAppTemplateDefinition.Button(type, MetaJson.text(button, "text"), url,
                MetaJson.text(button, "phone_number"), example);
    }

    /**
     * {@code example.body_text} is a list holding one list of values in placeholder order
     * ({@code [["Priya","Arjun"]]}); a flat list of values is read as that inner list.
     */
    private static List<String> bodyExamples(JsonNode bodyText) {
        if (!bodyText.isArray() || bodyText.isEmpty()) {
            return List.of();
        }
        JsonNode first = bodyText.get(0);
        return strings(first.isArray() ? first : bodyText);
    }

    /** The text values of an array, in order; anything but an array is empty, a non-text element {@code null}. */
    private static List<String> strings(JsonNode array) {
        if (!array.isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(value.isValueNode() && !value.isNull() ? value.asText() : null));
        return values;
    }

    /**
     * The example of a URL button's dynamic suffix. Meta stores the whole example URL
     * ({@code ["https://shop.example/t/ABC123"]} for {@code https://shop.example/t/{{1}}}), so the
     * suffix is what the example has in place of the placeholder: the example without the URL's
     * static text before and after it. An example that does not start with that text is taken as
     * the suffix itself. {@code null} when the URL has no placeholder or there is no example.
     */
    static String urlSuffixExample(String url, JsonNode example) {
        JsonNode first = example != null && example.isArray() ? example.get(0) : example;
        String value = textOf(first);
        if (url == null || value == null || value.isEmpty()) {
            return null;
        }
        Matcher placeholder = URL_PLACEHOLDER.matcher(url);
        if (!placeholder.find()) {
            return null;
        }
        String prefix = url.substring(0, placeholder.start());
        String rest = url.substring(placeholder.end());
        if (!value.startsWith(prefix)) {
            return value;
        }
        String suffix = value.substring(prefix.length());
        if (!rest.isEmpty() && suffix.endsWith(rest) && suffix.length() > rest.length()) {
            suffix = suffix.substring(0, suffix.length() - rest.length());
        }
        return suffix.isEmpty() ? null : suffix;
    }

    private static String textOf(JsonNode node) {
        return node != null && node.isValueNode() && !node.isNull() ? node.asText() : null;
    }

    /** {@code quality_score} is an object with a {@code score}; older answers give the text itself. */
    private static String qualityRating(JsonNode quality) {
        if (quality == null || quality.isNull()) {
            return null;
        }
        String score = quality.isObject() ? MetaJson.text(quality, "score") : quality.asText();
        return score == null || score.isBlank() ? null : score.strip().toUpperCase(Locale.ROOT);
    }

    /**
     * Meta's {@code rejected_reason} when it names one ({@code NONE} does not). The template object
     * has no field for why a template is paused or disabled, so for those the reason says what is
     * known: the state and the quality rating behind it.
     */
    private static String reason(Status status, String rejectedReason, String quality) {
        if (rejectedReason != null && !rejectedReason.isBlank() && !"NONE".equalsIgnoreCase(rejectedReason.strip())) {
            return rejectedReason.strip();
        }
        if (status == Status.PAUSED || status == Status.DISABLED) {
            String state = status == Status.PAUSED ? "Paused" : "Disabled";
            return quality == null ? state + " by Meta" : state + " by Meta; quality rating " + quality;
        }
        return null;
    }

    private static String upper(String value) {
        return value == null ? "" : value.toUpperCase(Locale.ROOT);
    }
}
