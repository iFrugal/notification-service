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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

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
 *   <li>The requests of one lookup take at most the connection's timeout (the provider's
 *       {@code timeout}, default 10s) together, measured on a monotonic clock and enforced around
 *       the whole exchange including the body, and at most {@value #MAX_PAGES} pages. Resolving
 *       the connection (a {@link MetaCredentialsProvider}, for example) runs before and outside
 *       that budget.</li>
 *   <li>{@code FOUND} and {@code NOT_FOUND} are cached per account, template name and language
 *       for the TTL, in a bounded cache; {@code UNAVAILABLE} is not cached, so the next lookup
 *       asks again. {@link #evict}, {@link #refresh} and {@link #evictAll} drop entries, and a
 *       lookup that started before an eviction never writes its older answer back.</li>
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

    /** Runs each request so the whole exchange, body included, can be bounded and abandoned. */
    private static final ExecutorService REQUESTS = Executors.newVirtualThreadPerTaskExecutor();

    private final MetaHttpTransport transport;
    private final MetaTemplateConnectionResolver connections;
    private final Clock clock;
    private final Ticker ticker;
    private final Cache<CacheKey, WhatsAppTemplateLookup> cache;
    /** Sequence of evictions; a lookup only stores its answer when no eviction happened since it started. */
    private final AtomicLong evictions = new AtomicLong();
    private final Cache<CacheKey, Long> evictedAt;
    private volatile long evictedAllAt;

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
        this.ticker = Objects.requireNonNull(ticker, "ticker");
        this.cache = Caffeine.newBuilder().expireAfterWrite(cacheTtl).maximumSize(cacheMaxSize).ticker(ticker).build();
        this.evictedAt = Caffeine.newBuilder().expireAfterWrite(cacheTtl).maximumSize(cacheMaxSize).ticker(ticker)
                .build();
    }

    @Override
    public WhatsAppTemplateLookup find(String tenantId, String name, String language) {
        return lookup(tenantId, name, language, false);
    }

    /** Evicts, then asks Meta without reading the cache, and caches the fresh answer. */
    @Override
    public WhatsAppTemplateLookup refresh(String tenantId, String name, String language) {
        return lookup(tenantId, name, language, true);
    }

    @Override
    public void evict(String tenantId, String name, String language) {
        if (name == null || language == null) {
            return;
        }
        try {
            connections.resolve(tenantId)
                    .ifPresent(connection -> evict(CacheKey.of(connection, name.strip(), language.strip())));
        } catch (RuntimeException e) {
            log.debug("Meta template definitions: nothing evicted, the connection could not be resolved: {}",
                    e.getClass().getSimpleName());
        }
    }

    /** Forget every cached definition. */
    public void evictAll() {
        evictedAllAt = evictions.incrementAndGet();
        cache.invalidateAll();
    }

    private void evict(CacheKey key) {
        // Record first, then invalidate: a lookup storing concurrently either sees the record or is removed.
        evictedAt.put(key, evictions.incrementAndGet());
        cache.invalidate(key);
    }

    private WhatsAppTemplateLookup lookup(String tenantId, String name, String language, boolean refresh) {
        if (name == null || name.isBlank() || language == null || language.isBlank()) {
            return WhatsAppTemplateLookup.notFound("A template name and a language are required");
        }
        String wantedName = name.strip();
        String wantedLanguage = language.strip();
        MetaTemplateConnection connection;
        try {
            Optional<MetaTemplateConnection> resolved = connections.resolve(tenantId);
            if (resolved.isEmpty()) {
                return WhatsAppTemplateLookup.notConnected(NOT_CONNECTED_MESSAGE);
            }
            connection = resolved.get();
        } catch (RuntimeException e) {
            // Includes a resolver that returns null instead of an empty Optional.
            log.warn("Meta template definitions: the connection could not be resolved: {}",
                    e.getClass().getSimpleName());
            return WhatsAppTemplateLookup.unavailable("The Meta connection could not be resolved ("
                    + e.getClass().getSimpleName() + ")");
        }
        CacheKey key = CacheKey.of(connection, wantedName, wantedLanguage);
        if (refresh) {
            evict(key);
        } else {
            WhatsAppTemplateLookup cached = cache.getIfPresent(key);
            if (cached != null) {
                return cached;
            }
        }
        long started = evictions.get();
        WhatsAppTemplateLookup fetched = fetch(connection, wantedName, wantedLanguage);
        if (fetched.outcome() != WhatsAppTemplateLookup.Outcome.UNAVAILABLE) {
            store(key, fetched, started);
        }
        return fetched;
    }

    /** Cache {@code fetched} unless an eviction happened after the lookup started. */
    private void store(CacheKey key, WhatsAppTemplateLookup fetched, long started) {
        cache.asMap().compute(key, (k, current) -> {
            Long evicted = evictedAt.getIfPresent(k);
            boolean stale = evictedAllAt > started || (evicted != null && evicted > started);
            return stale ? current : fetched;
        });
    }

    private WhatsAppTemplateLookup fetch(MetaTemplateConnection connection, String name, String language) {
        long deadline = ticker.read() + connection.timeout().toNanos();
        URI first = URI.create(connection.templatesUri() + "?name=" + encode(name) + "&fields="
                + encode(MetaTemplateJson.FIELDS));
        URI uri = first;
        for (int page = 1; page <= MAX_PAGES; page++) {
            Page result = page(connection, uri, deadline, name, language);
            if (result.lookup() != null) {
                return result.lookup();
            }
            if (result.after() == null) {
                return WhatsAppTemplateLookup.notFound("Meta has no template '" + name + "' in language '"
                        + language + "' in WhatsApp Business Account " + connection.businessAccountId());
            }
            // Follow our own URL with Meta's cursor, never Meta's absolute "next" link: the token goes only to base-url.
            uri = URI.create(first + "&after=" + encode(result.after()));
        }
        return unavailable(connection, "Meta listed more than " + MAX_PAGES
                + " pages of templates with a similar name without this language");
    }

    /** One page: a final lookup (found or failed), or the cursor of the next page ({@code null} for none). */
    private record Page(WhatsAppTemplateLookup lookup, String after) {
    }

    private Page page(MetaTemplateConnection connection, URI uri, long deadline, String name, String language) {
        long remaining = deadline - ticker.read();
        if (remaining <= 0) {
            return new Page(unavailable(connection, "Meta did not answer within " + connection.timeout()), null);
        }
        MetaHttpResponse response;
        try {
            response = execute(new MetaHttpRequest("GET", uri, Map.of(
                    "Authorization", "Bearer " + connection.accessToken(),
                    "Accept", "application/json"), null, Duration.ofNanos(remaining)), remaining);
        } catch (TimeoutException _) {
            return new Page(unavailable(connection, "Meta did not answer within " + connection.timeout()), null);
        } catch (MetaTransportException e) {
            return new Page(unavailable(connection, "Meta could not be reached: " + e.getMessage()), null);
        } catch (RuntimeException e) {
            return new Page(unavailable(connection, "Meta could not be reached (" + e.getClass().getSimpleName()
                    + ")"), null);
        }
        if (!response.isSuccess()) {
            return new Page(unavailable(connection, httpError(response)), null);
        }
        Optional<ObjectNode> body = MetaJson.readObject(response.body());
        if (body.isEmpty() || !body.get().path("data").isArray()) {
            return new Page(unavailable(connection, "Meta answered HTTP " + response.statusCode()
                    + " without a list of templates"), null);
        }
        for (JsonNode template : body.get().path("data")) {
            if (MetaTemplateJson.matches(template, name, language)) {
                return new Page(WhatsAppTemplateLookup.found(MetaTemplateJson.definition(template, clock.instant())),
                        null);
            }
        }
        JsonNode paging = body.get().path("paging");
        String after = MetaJson.text(paging.path("cursors"), "after");
        boolean more = paging.hasNonNull("next") && after != null && !after.isBlank();
        return new Page(null, more ? after : null);
    }

    /**
     * The transport's answer within {@code remainingNanos}, body included: a transport that keeps
     * reading past it is interrupted and abandoned.
     */
    private MetaHttpResponse execute(MetaHttpRequest request, long remainingNanos)
            throws MetaTransportException, TimeoutException {
        Future<MetaHttpResponse> exchange = REQUESTS.submit(() -> transport.execute(request));
        try {
            return exchange.get(remainingNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            exchange.cancel(true);
            throw e;
        } catch (InterruptedException e) {
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            throw MetaTransportException.afterSend("interrupted while waiting for Meta", e);
        } catch (ExecutionException e) {
            switch (e.getCause()) {
                case MetaTransportException transportFailure -> throw transportFailure;
                case RuntimeException runtime -> throw runtime;
                default -> throw new IllegalStateException(e.getCause());
            }
        }
    }

    private static WhatsAppTemplateLookup unavailable(MetaTemplateConnection connection, String message) {
        String safe = scrub(message, connection.accessToken());
        log.warn("Meta template definition unavailable: {}", safe);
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
     * Remove the token should it ever be echoed, drop line breaks, and keep the message short. A
     * token shorter than {@value #MIN_SCRUBBED_TOKEN_LENGTH} characters is not a real one and would
     * only mangle the text.
     */
    static String scrub(String message, String token) {
        String safe = message == null ? "" : message;
        if (token != null && token.length() >= MIN_SCRUBBED_TOKEN_LENGTH) {
            safe = safe.replace(token, "(hidden)");
        }
        safe = safe.replace('\r', ' ').replace('\n', ' ');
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
