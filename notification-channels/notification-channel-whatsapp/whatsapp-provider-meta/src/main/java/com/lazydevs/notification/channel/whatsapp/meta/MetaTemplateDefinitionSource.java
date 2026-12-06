package com.lazydevs.notification.channel.whatsapp.meta;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinitionSource;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateLookup;
import lombok.extern.slf4j.Slf4j;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Reads approved message templates from the WhatsApp Cloud API (DD-45):
 * {@code GET {base-url}/{api-version}/{waba-id}/message_templates?name=...&fields=...} with the
 * tenant's access token, following the {@code after} cursor while Meta reports more pages.
 *
 * <ul>
 *   <li>Never throws: a tenant without a WABA id is {@code NOT_CONNECTED}; an answer without the
 *       template in that language is {@code NOT_FOUND}; no answer, an HTTP error, an
 *       unreadable body or a failing {@link MetaTemplateConnectionResolver} is
 *       {@code UNAVAILABLE} with a message.</li>
 *   <li>One lookup takes at most the connection's timeout (the provider's {@code timeout},
 *       default 10s) across all its pages, and at most {@value #MAX_PAGES} pages.</li>
 *   <li>{@code FOUND} and {@code NOT_FOUND} are cached per account, template name and language
 *       for the TTL, in a bounded cache; {@code UNAVAILABLE} is not cached, so the next lookup
 *       asks again. {@link #evict}, {@link #refresh} and {@link #evictAll} drop entries.</li>
 *   <li>Logs and messages never contain the access token.</li>
 * </ul>
 *
 * @since 1.7.0
 */
@Slf4j
public class MetaTemplateDefinitionSource implements WhatsAppTemplateDefinitionSource {

    /** Default time a definition is cached. */
    public static final Duration DEFAULT_CACHE_TTL = Duration.ofMinutes(10);

    /** Default most cached definitions. */
    public static final long DEFAULT_CACHE_MAX_SIZE = 1000;

    /** Most pages read for one lookup. */
    static final int MAX_PAGES = 20;

    private static final int MAX_MESSAGE_LENGTH = 300;
    private static final int MIN_SCRUBBED_TOKEN_LENGTH = 8;
    static final String NOT_CONNECTED_MESSAGE = "No WhatsApp Business Account is connected for this tenant: set"
            + " 'waba-id' next to 'phone-number-id' in its Meta provider properties";

    private final MetaHttpTransport transport;
    private final MetaTemplateConnectionResolver connections;
    private final Clock clock;
    private final Cache<CacheKey, WhatsAppTemplateLookup> cache;

    /**
     * @param transport    the HTTP transport; {@code null} means {@link JdkMetaHttpTransport#shared()}
     * @param connections  finds each tenant's account and token
     * @param cacheTtl     how long a definition is cached; must be positive
     * @param cacheMaxSize most cached definitions; must be positive
     * @throws IllegalArgumentException when the TTL or the size is not positive
     */
    public MetaTemplateDefinitionSource(MetaHttpTransport transport, MetaTemplateConnectionResolver connections,
                                        Duration cacheTtl, long cacheMaxSize) {
        this(transport, connections, cacheTtl, cacheMaxSize, Clock.systemUTC(), Ticker.systemTicker());
    }

    MetaTemplateDefinitionSource(MetaHttpTransport transport, MetaTemplateConnectionResolver connections,
                                 Duration cacheTtl, long cacheMaxSize, Clock clock, Ticker ticker) {
        Objects.requireNonNull(cacheTtl, "cacheTtl");
        if (cacheTtl.isZero() || cacheTtl.isNegative()) {
            throw new IllegalArgumentException("cacheTtl must be positive");
        }
        if (cacheMaxSize < 1) {
            throw new IllegalArgumentException("cacheMaxSize must be positive");
        }
        this.transport = transport != null ? transport : JdkMetaHttpTransport.shared();
        this.connections = Objects.requireNonNull(connections, "connections");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.cache = Caffeine.newBuilder()
                .expireAfterWrite(cacheTtl)
                .maximumSize(cacheMaxSize)
                .ticker(Objects.requireNonNull(ticker, "ticker"))
                .build();
    }

    @Override
    public WhatsAppTemplateLookup find(String tenantId, String name, String language) {
        if (name == null || name.isBlank() || language == null || language.isBlank()) {
            return WhatsAppTemplateLookup.notFound("A template name and a language are required");
        }
        String wantedName = name.strip();
        String wantedLanguage = language.strip();
        MetaTemplateConnection connection;
        try {
            Optional<MetaTemplateConnection> resolved = connections.resolve(tenantId);
            if (resolved == null || resolved.isEmpty()) {
                return WhatsAppTemplateLookup.notConnected(NOT_CONNECTED_MESSAGE);
            }
            connection = resolved.get();
        } catch (RuntimeException e) {
            log.warn("Meta template definitions: the connection could not be resolved: {}",
                    e.getClass().getSimpleName());
            return WhatsAppTemplateLookup.unavailable("The Meta connection could not be resolved ("
                    + e.getClass().getSimpleName() + ")");
        }
        CacheKey key = CacheKey.of(connection, wantedName, wantedLanguage);
        WhatsAppTemplateLookup cached = cache.getIfPresent(key);
        if (cached != null) {
            return cached;
        }
        WhatsAppTemplateLookup fetched = fetch(connection, wantedName, wantedLanguage);
        if (fetched.outcome() != WhatsAppTemplateLookup.Outcome.UNAVAILABLE) {
            cache.put(key, fetched);
        }
        return fetched;
    }

    @Override
    public void evict(String tenantId, String name, String language) {
        if (name == null || language == null) {
            return;
        }
        try {
            Optional<MetaTemplateConnection> resolved = connections.resolve(tenantId);
            if (resolved != null) {
                resolved.ifPresent(connection ->
                        cache.invalidate(CacheKey.of(connection, name.strip(), language.strip())));
            }
        } catch (RuntimeException e) {
            log.debug("Meta template definitions: nothing evicted, the connection could not be resolved: {}",
                    e.getClass().getSimpleName());
        }
    }

    /** Forget every cached definition. */
    public void evictAll() {
        cache.invalidateAll();
    }

    private WhatsAppTemplateLookup fetch(MetaTemplateConnection connection, String name, String language) {
        Instant deadline = clock.instant().plus(connection.timeout());
        String query = "?name=" + encode(name) + "&fields=" + encode(MetaTemplateJson.FIELDS);
        URI first = URI.create(connection.templatesUri() + query);
        URI uri = first;
        for (int page = 1; page <= MAX_PAGES; page++) {
            Duration remaining = Duration.between(clock.instant(), deadline);
            if (remaining.isZero() || remaining.isNegative()) {
                return unavailable(connection, name, language,
                        "Meta did not answer within " + connection.timeout());
            }
            MetaHttpResponse response;
            try {
                response = transport.execute(new MetaHttpRequest("GET", uri, Map.of(
                        "Authorization", "Bearer " + connection.accessToken(),
                        "Accept", "application/json"), null, remaining));
            } catch (MetaTransportException e) {
                return unavailable(connection, name, language, "Meta could not be reached: " + e.getMessage());
            } catch (RuntimeException e) {
                return unavailable(connection, name, language,
                        "Meta could not be reached (" + e.getClass().getSimpleName() + ")");
            }
            if (!response.isSuccess()) {
                return unavailable(connection, name, language, httpError(response));
            }
            Optional<ObjectNode> body = MetaJson.readObject(response.body());
            if (body.isEmpty() || !body.get().path("data").isArray()) {
                return unavailable(connection, name, language, "Meta answered HTTP " + response.statusCode()
                        + " without a list of templates");
            }
            for (JsonNode template : body.get().path("data")) {
                if (MetaTemplateJson.matches(template, name, language)) {
                    log.debug("Meta template definition {} ({}) read on page {}", name, language, page);
                    return WhatsAppTemplateLookup.found(MetaTemplateJson.definition(template, clock.instant()));
                }
            }
            JsonNode paging = body.get().path("paging");
            String after = MetaJson.text(paging.path("cursors"), "after");
            if (!paging.hasNonNull("next") || after == null || after.isBlank()) {
                return WhatsAppTemplateLookup.notFound("Meta has no template '" + name + "' in language '"
                        + language + "' in WhatsApp Business Account " + connection.businessAccountId());
            }
            // Follow our own URL with Meta's cursor, never Meta's absolute "next" link: the token goes only to base-url.
            uri = URI.create(first + "&after=" + encode(after));
        }
        return unavailable(connection, name, language, "Meta listed more than " + MAX_PAGES
                + " pages of templates named like '" + name + "' without this language");
    }

    private static WhatsAppTemplateLookup unavailable(MetaTemplateConnection connection, String name,
                                                      String language, String message) {
        String safe = scrub(message, connection.accessToken());
        log.warn("Meta template definition {} ({}) unavailable: {}", name, language, safe);
        return WhatsAppTemplateLookup.unavailable(safe);
    }

    /** {@code Meta answered HTTP 401 (code 190): Invalid OAuth access token.} */
    private static String httpError(MetaHttpResponse response) {
        StringBuilder message = new StringBuilder("Meta answered HTTP ").append(response.statusCode());
        MetaJson.readObject(response.body()).map(body -> body.get("error")).ifPresent(error -> {
            String code = MetaJson.text(error, "code");
            String subcode = MetaJson.text(error, "error_subcode");
            String text = MetaJson.text(error, "message");
            if (code != null) {
                message.append(" (code ").append(code);
                if (subcode != null) {
                    message.append(", subcode ").append(subcode);
                }
                message.append(')');
            }
            if (text != null && !text.isBlank()) {
                message.append(": ").append(text.strip());
            }
        });
        return message.toString();
    }

    /**
     * Remove the token should it ever be echoed, and keep the message short. A token shorter than
     * {@value #MIN_SCRUBBED_TOKEN_LENGTH} characters is not a real one and would only mangle the text.
     */
    static String scrub(String message, String token) {
        String safe = message == null ? "" : message;
        if (token != null && token.length() >= MIN_SCRUBBED_TOKEN_LENGTH) {
            safe = safe.replace(token, "(hidden)");
        }
        return safe.length() > MAX_MESSAGE_LENGTH ? safe.substring(0, MAX_MESSAGE_LENGTH) + "..." : safe;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @Override
    public String toString() {
        return "MetaTemplateDefinitionSource[connections=" + connections + ", cached=" + cache.estimatedSize() + "]";
    }

    /** One cached lookup: tenants sharing an account share its entries. */
    private record CacheKey(String baseUrl, String apiVersion, String businessAccountId, String name,
                            String language) {

        static CacheKey of(MetaTemplateConnection connection, String name, String language) {
            return new CacheKey(connection.baseUrl().toString(), connection.apiVersion(),
                    connection.businessAccountId(), name, language.toLowerCase(Locale.ROOT));
        }
    }
}
