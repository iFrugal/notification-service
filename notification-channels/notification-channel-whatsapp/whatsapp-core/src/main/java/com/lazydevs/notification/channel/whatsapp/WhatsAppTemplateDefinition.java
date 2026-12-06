package com.lazydevs.notification.channel.whatsapp;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * A WhatsApp template as the provider holds it (DD-45): its approval state and its wording,
 * which a {@link WhatsAppTemplateBinding} does not carry.
 *
 * <p>Read through a {@link WhatsAppTemplateDefinitionSource}. The components are the ones a
 * template is submitted with, so a later submit side can send the same type back.
 *
 * @param name          the template name, for example {@code order_shipped}
 * @param language      the language code, for example {@code en} or {@code en_US}
 * @param status        the approval state
 * @param category      the template category
 * @param qualityRating the provider's quality rating, for example {@code GREEN}, {@code YELLOW}
 *                      or {@code RED}; {@code null} when the provider gave none
 * @param reason        why the template is rejected, paused or disabled; {@code null} when there is none
 * @param header        the header, {@code null} when the template has none
 * @param body          the body text with its {@code {{n}}} placeholders, {@code null} when absent
 * @param footer        the footer text, {@code null} when absent
 * @param buttons       the buttons in template order; never {@code null}
 * @param fetchedAt     when the definition was read from the provider
 * @since 1.7.0
 */
public record WhatsAppTemplateDefinition(
        String name,
        String language,
        Status status,
        Category category,
        String qualityRating,
        String reason,
        Header header,
        String body,
        String footer,
        List<Button> buttons,
        Instant fetchedAt) {

    /**
     * Validates and copies the arguments.
     *
     * @throws NullPointerException when the name, the language or the fetch time is {@code null}
     */
    public WhatsAppTemplateDefinition {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(language, "language");
        Objects.requireNonNull(fetchedAt, "fetchedAt");
        status = status == null ? Status.UNKNOWN : status;
        category = category == null ? Category.UNKNOWN : category;
        buttons = buttons == null ? List.of() : List.copyOf(buttons);
    }

    /** Approval state of a template; any state this library does not know is {@link #UNKNOWN}. */
    public enum Status {
        APPROVED, PENDING, REJECTED, PAUSED, DISABLED, UNKNOWN;

        /**
         * @param value the provider's status text, any case
         * @return the status, {@link #UNKNOWN} for {@code null} or an unknown value
         */
        public static Status of(String value) {
            return parse(Status.class, value, UNKNOWN);
        }
    }

    /** Template category; any category this library does not know is {@link #UNKNOWN}. */
    public enum Category {
        UTILITY, MARKETING, AUTHENTICATION, UNKNOWN;

        /**
         * @param value the provider's category text, any case
         * @return the category, {@link #UNKNOWN} for {@code null} or an unknown value
         */
        public static Category of(String value) {
            return parse(Category.class, value, UNKNOWN);
        }
    }

    /** Header format; any format this library does not know is {@link #UNKNOWN}. */
    public enum HeaderFormat {
        TEXT, IMAGE, VIDEO, DOCUMENT, LOCATION, UNKNOWN;

        /**
         * @param value the provider's format text, any case
         * @return the format, {@link #UNKNOWN} for {@code null} or an unknown value
         */
        public static HeaderFormat of(String value) {
            return parse(HeaderFormat.class, value, UNKNOWN);
        }
    }

    /** Button type; any type this library does not know (OTP, flow, catalog) is {@link #OTHER}. */
    public enum ButtonType {
        URL, QUICK_REPLY, PHONE_NUMBER, COPY_CODE, OTHER;

        /**
         * @param value the provider's button type text, any case
         * @return the type, {@link #OTHER} for {@code null} or an unknown value
         */
        public static ButtonType of(String value) {
            return parse(ButtonType.class, value, OTHER);
        }
    }

    /**
     * The template header.
     *
     * @param format the header format
     * @param text   the header text with its {@code {{n}}} placeholders; {@code null} unless the
     *               format is {@link HeaderFormat#TEXT}
     */
    public record Header(HeaderFormat format, String text) {

        /** Defaults a missing format to {@link HeaderFormat#UNKNOWN}. */
        public Header {
            format = format == null ? HeaderFormat.UNKNOWN : format;
        }
    }

    /**
     * One button.
     *
     * @param type        the button type
     * @param text        the button label
     * @param url         the URL of a {@link ButtonType#URL} button, possibly ending in a dynamic
     *                    {@code {{1}}} suffix; {@code null} for other types
     * @param phoneNumber the number of a {@link ButtonType#PHONE_NUMBER} button; {@code null} for other types
     */
    public record Button(ButtonType type, String text, String url, String phoneNumber) {

        /** Defaults a missing type to {@link ButtonType#OTHER}. */
        public Button {
            type = type == null ? ButtonType.OTHER : type;
        }
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String value, E fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Enum.valueOf(type, value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException _) {
            return fallback;
        }
    }
}
