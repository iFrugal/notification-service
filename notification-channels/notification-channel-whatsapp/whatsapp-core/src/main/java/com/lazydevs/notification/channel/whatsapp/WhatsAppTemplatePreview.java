package com.lazydevs.notification.channel.whatsapp;

import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.ButtonType;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.Category;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinition.Status;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateLookup.Outcome;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A WhatsApp binding previewed against the template the provider approved (DD-45): the
 * approval state, the header, body and footer as approved and filled with sample values, the
 * buttons with their URLs, and whether the binding fills every placeholder.
 *
 * <p>Returned by the template admin service as the {@code payload} of a WhatsApp preview when
 * a {@link WhatsAppTemplateDefinitionSource} is configured. Without a definition
 * ({@code lookup} other than {@code FOUND}) only {@code name}, {@code language}, {@code lookup}
 * and {@code message} are set, and {@code buttons} is empty.
 *
 * @param channel    always {@code whatsapp}, so a UI can tell this payload from others
 * @param name       the template name of the binding
 * @param language   the language of the binding
 * @param lookup     what the provider lookup found
 * @param message    why there is no definition, for display; {@code null} when found
 * @param definition approval state of the template; {@code null} unless found
 * @param header     the header; {@code null} when the template has none or was not found
 * @param body       the body; {@code null} when the template has none or was not found
 * @param footer     the footer, which has no variables; {@code null} when absent or not found
 * @param buttons    the buttons in template order; empty when not found
 * @param variables  binding variables against the template's placeholders; {@code null} unless found
 * @since 1.7.0
 */
public record WhatsAppTemplatePreview(
        String channel,
        String name,
        String language,
        Outcome lookup,
        String message,
        Definition definition,
        Part header,
        Part body,
        Part footer,
        List<ButtonPreview> buttons,
        VariableChecks variables) {

    /** Copies the button list. */
    public WhatsAppTemplatePreview {
        buttons = buttons == null ? List.of() : List.copyOf(buttons);
    }

    /**
     * Preview a binding against the outcome of its definition lookup. Binding variable {@code i}
     * (from 0) of the header or the body fills placeholder {@code {{i+1}}} of that part, and the
     * variable of a binding button fills the dynamic suffix of the URL button at its index, as on
     * the send path. Values are the model's entries for the binding's {@code templateData} keys;
     * where the model has no value or an empty one, the provider's example for the placeholder
     * is shown instead (since 1.7.1).
     *
     * @param binding the binding
     * @param lookup  the outcome of looking up {@code binding}'s name and language
     * @param model   sample values by {@code templateData} key; {@code null} for none
     * @return the preview
     */
    public static WhatsAppTemplatePreview of(WhatsAppTemplateBinding binding, WhatsAppTemplateLookup lookup,
                                             Map<String, ?> model) {
        return WhatsAppPreviewBuilder.build(Objects.requireNonNull(binding, "binding"),
                Objects.requireNonNull(lookup, "lookup"), model);
    }

    /**
     * The approval state of the template.
     *
     * @param status        the approval state
     * @param category      the category
     * @param qualityRating the quality rating, {@code null} when none
     * @param reason        why it is rejected, paused or disabled, {@code null} when none
     * @param fetchedAt     when it was read from the provider
     */
    public record Definition(Status status, Category category, String qualityRating, String reason,
                             Instant fetchedAt) {
    }

    /**
     * One text part of the template.
     *
     * @param format   the header format ({@code TEXT}, {@code IMAGE}, ...); {@code null} for body and footer
     * @param raw      the approved text with its {@code {{n}}} placeholders; {@code null} for a media header
     * @param rendered the text with sample values; a placeholder without a value stays as it is
     * @param segments {@code rendered} cut into text and variables, in order
     */
    public record Part(String format, String raw, String rendered, List<Segment> segments) {

        /** Copies the segments. */
        public Part {
            segments = segments == null ? List.of() : List.copyOf(segments);
        }
    }

    /**
     * A run of literal text or one placeholder. Concatenating the {@code text} of every segment
     * gives the rendered text.
     *
     * <p>The value of a placeholder with a binding variable is the model's value for its key when
     * that is not empty, otherwise the provider's example for the placeholder ({@code sampleSource}
     * {@value WhatsAppTemplatePreview#SAMPLE_SOURCE_MODEL} or {@value WhatsAppTemplatePreview#SAMPLE_SOURCE_META_EXAMPLE}). A placeholder without
     * a binding variable shows as written even when the provider has an example for it, so the
     * missing variable stays visible.
     *
     * @param type         {@value #TYPE_TEXT} or {@value #TYPE_VARIABLE}
     * @param text         the literal text, or for a variable its value, or its placeholder when it has no value
     * @param index        the placeholder's position, 1 for {@code {{1}}}; {@code null} for text and
     *                     for a named placeholder
     * @param placeholder  the placeholder as written, for example {@code {{1}}}; {@code null} for text
     * @param key          the binding's {@code templateData} key for the placeholder; {@code null} for
     *                     text and when the binding has no variable for it
     * @param value        the sample value; {@code null} for text and when neither the model nor the
     *                     provider's example gives one
     * @param example      the provider's example value for the placeholder, shown or not; {@code null}
     *                     for text and when the provider has none (since 1.7.1)
     * @param sampleSource where {@code value} came from: {@value WhatsAppTemplatePreview#SAMPLE_SOURCE_MODEL},
     *                     {@value WhatsAppTemplatePreview#SAMPLE_SOURCE_META_EXAMPLE}, or {@code null} for text and when the
     *                     placeholder shows as written (since 1.7.1)
     */
    public record Segment(String type, String text, Integer index, String placeholder, String key, String value,
                          String example, String sampleSource) {

        /** Segment type of literal text. */
        public static final String TYPE_TEXT = "text";
        /** Segment type of a placeholder. */
        public static final String TYPE_VARIABLE = "variable";

        /** A segment without example and sample source, as in 1.7.0. */
        public Segment(String type, String text, Integer index, String placeholder, String key, String value) {
            this(type, text, index, placeholder, key, value, null, null);
        }
    }

    /** {@code sampleSource} of a value taken from the sample model the preview was given. */
    public static final String SAMPLE_SOURCE_MODEL = "model";
    /** {@code sampleSource} of a value taken from the provider's example, the model having none. */
    public static final String SAMPLE_SOURCE_META_EXAMPLE = "meta-example";

    /**
     * One button.
     *
     * @param index       the button's position in the template, from 0
     * @param type        the button type
     * @param text        the label
     * @param url         the approved URL, with a dynamic {@code {{1}}} suffix when it has one;
     *                    {@code null} for other types
     * @param resolvedUrl the URL with the sample value for the suffix; the approved URL when there is
     *                    no suffix or no value; {@code null} for other types
     * @param phoneNumber the number of a phone button, {@code null} for other types
     * @param variable     the binding's {@code templateData} key for this button, {@code null} when none
     * @param value        the sample value of {@code variable}: the model's when not empty, otherwise
     *                     the provider's example for a URL suffix; {@code null} when none
     * @param urlSegments  {@code resolvedUrl} cut into text and variables; empty for other types
     * @param example      the provider's example for the URL's dynamic suffix (the suffix only);
     *                     {@code null} when none and for other types (since 1.7.1)
     * @param sampleSource where {@code value} came from: {@link WhatsAppTemplatePreview#SAMPLE_SOURCE_MODEL},
     *                     {@link WhatsAppTemplatePreview#SAMPLE_SOURCE_META_EXAMPLE}, or {@code null} when there is no value
     *                     (since 1.7.1)
     */
    public record ButtonPreview(int index, ButtonType type, String text, String url, String resolvedUrl,
                                String phoneNumber, String variable, String value, List<Segment> urlSegments,
                                String example, String sampleSource) {

        /** Copies the segments. */
        public ButtonPreview {
            urlSegments = urlSegments == null ? List.of() : List.copyOf(urlSegments);
        }

        /** A button preview without example and sample source, as in 1.7.0. */
        public ButtonPreview(int index, ButtonType type, String text, String url, String resolvedUrl,
                             String phoneNumber, String variable, String value, List<Segment> urlSegments) {
            this(index, type, text, url, resolvedUrl, phoneNumber, variable, value, urlSegments, null, null);
        }
    }

    /**
     * Whether the binding fills exactly the placeholders of the approved template.
     *
     * @param ok      whether every check is ok
     * @param header  the header check
     * @param body    the body check
     * @param buttons one check per URL button, and per binding button that points at no URL button
     */
    public record VariableChecks(boolean ok, VariableCheck header, VariableCheck body, List<VariableCheck> buttons) {

        /** Copies the button checks. */
        public VariableChecks {
            buttons = buttons == null ? List.of() : List.copyOf(buttons);
        }
    }

    /**
     * Binding variables of one part against the template's placeholders in it.
     *
     * @param part        {@code header}, {@code body} or {@code button}
     * @param buttonIndex the button's position for {@code button}, otherwise {@code null}
     * @param bound       how many variables the binding gives
     * @param expected    how many placeholders the approved template has
     * @param ok          whether they match: nothing missing and nothing unused
     * @param missing     placeholders without a binding variable, for example {@code {{7}}}
     * @param unused      binding variables without a placeholder
     */
    public record VariableCheck(String part, Integer buttonIndex, int bound, int expected, boolean ok,
                                List<String> missing, List<String> unused) {

        /** Copies the lists. */
        public VariableCheck {
            missing = missing == null ? List.of() : List.copyOf(missing);
            unused = unused == null ? List.of() : List.copyOf(unused);
        }
    }
}
