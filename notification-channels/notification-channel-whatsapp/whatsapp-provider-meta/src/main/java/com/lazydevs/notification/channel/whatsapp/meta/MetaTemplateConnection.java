package com.lazydevs.notification.channel.whatsapp.meta;

import java.net.URI;
import java.time.Duration;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Where and how {@link MetaTemplateDefinitionSource} reads a tenant's message templates (DD-45):
 * {@code GET {baseUrl}/{apiVersion}/{businessAccountId}/message_templates} with the access token.
 *
 * <p>{@link #toString()} never prints the access token.
 *
 * @param baseUrl           Graph API base URL, without a trailing slash
 * @param apiVersion        Graph API version, for example {@code v25.0}
 * @param timeout           how long one lookup may take in total, across pages
 * @param accessToken       a token with the {@code whatsapp_business_management} permission
 * @param businessAccountId the WhatsApp Business Account (WABA) id, numeric
 * @since 1.7.0
 */
public record MetaTemplateConnection(URI baseUrl, String apiVersion, Duration timeout, String accessToken,
                                     String businessAccountId) {

    private static final Pattern NUMERIC_ID = Pattern.compile("\\d{1,32}");

    /**
     * Validates the arguments; the account id is numeric, which keeps it safe in the request path.
     *
     * @throws IllegalArgumentException when a value is missing, the timeout is not positive or
     *                                  the account id is not numeric
     */
    public MetaTemplateConnection {
        Objects.requireNonNull(baseUrl, "baseUrl");
        Objects.requireNonNull(apiVersion, "apiVersion");
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        if (accessToken == null || accessToken.isBlank()) {
            throw new IllegalArgumentException("access token is required");
        }
        accessToken = accessToken.strip();
        businessAccountId = Objects.requireNonNullElse(businessAccountId, "").strip();
        if (!NUMERIC_ID.matcher(businessAccountId).matches()) {
            throw new IllegalArgumentException("WABA id must be numeric");
        }
    }

    /**
     * A connection with the endpoint and timeout of a provider's settings.
     *
     * @param settings          the tenant's Meta settings
     * @param accessToken       the access token
     * @param businessAccountId the WABA id
     * @return the connection
     */
    public static MetaTemplateConnection of(MetaSettings settings, String accessToken, String businessAccountId) {
        return new MetaTemplateConnection(settings.baseUrl(), settings.apiVersion(), settings.timeout(), accessToken,
                businessAccountId);
    }

    /** @return {@code <base-url>/<api-version>/<waba-id>/message_templates} */
    URI templatesUri() {
        return URI.create(baseUrl + "/" + apiVersion + "/" + businessAccountId + "/message_templates");
    }

    /** Never the access token. */
    @Override
    public String toString() {
        return "MetaTemplateConnection[baseUrl=" + baseUrl + ", apiVersion=" + apiVersion + ", timeout=" + timeout
                + ", businessAccountId=" + businessAccountId + ", accessToken=(hidden)]";
    }
}
