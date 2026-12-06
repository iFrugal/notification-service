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

/**
 * Maps a Graph API message template object onto a {@link WhatsAppTemplateDefinition} (DD-45).
 * Kept apart from the HTTP calls so a submit side can map the other way in the same place.
 */
final class MetaTemplateJson {

    /** The fields requested; all are documented on the message template object. */
    static final String FIELDS = "name,language,status,category,components,quality_score,rejected_reason";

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
        String footer = null;
        List<WhatsAppTemplateDefinition.Button> buttons = new ArrayList<>();
        for (JsonNode component : node.path("components")) {
            String type = upper(MetaJson.text(component, "type"));
            switch (type) {
                case "HEADER" -> header = new WhatsAppTemplateDefinition.Header(
                        HeaderFormat.of(MetaJson.text(component, "format")), MetaJson.text(component, "text"));
                case "BODY" -> body = MetaJson.text(component, "text");
                case "FOOTER" -> footer = MetaJson.text(component, "text");
                case "BUTTONS" -> component.path("buttons").forEach(button -> buttons.add(
                        new WhatsAppTemplateDefinition.Button(ButtonType.of(MetaJson.text(button, "type")),
                                MetaJson.text(button, "text"), MetaJson.text(button, "url"),
                                MetaJson.text(button, "phone_number"))));
                default -> {
                    // Other components (carousel, limited-time offer) are not previewed.
                }
            }
        }
        return new WhatsAppTemplateDefinition(MetaJson.text(node, "name"), MetaJson.text(node, "language"), status,
                Category.of(MetaJson.text(node, "category")), quality,
                reason(status, MetaJson.text(node, "rejected_reason"), quality), header, body, footer, buttons,
                fetchedAt);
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
