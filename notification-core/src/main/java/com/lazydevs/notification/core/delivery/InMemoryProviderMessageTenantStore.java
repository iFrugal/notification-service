package com.lazydevs.notification.core.delivery;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.lazydevs.notification.api.delivery.ProviderMessageTenant;
import com.lazydevs.notification.api.delivery.ProviderMessageTenantStore;

import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * In-process {@link ProviderMessageTenantStore} (DD-39), the default for
 * {@code notification.webhooks.tenant-resolution.enabled=true} with the memory
 * store family.
 *
 * <p>Mappings live in this JVM only, so a callback that reaches another
 * instance than the one that sent finds nothing; use the JDBC store for more
 * than one instance. Bounded by {@code max-entries}; a mapping is live for
 * {@code ttl} from its {@link ProviderMessageTenant#createdAt()}.
 *
 * @since 1.4.0
 */
public class InMemoryProviderMessageTenantStore implements ProviderMessageTenantStore {

    private record Key(String providerName, String providerMessageId) {
    }

    private final Cache<Key, ProviderMessageTenant> mappings;
    private final Duration ttl;
    private final Clock clock;

    /**
     * @param ttl        how long a mapping is live after its {@code createdAt}, positive
     * @param maxEntries most mappings kept, at least 1
     * @param clock      the clock that decides expiry
     */
    public InMemoryProviderMessageTenantStore(Duration ttl, long maxEntries, Clock clock) {
        if (ttl == null || !ttl.isPositive()) {
            throw new IllegalArgumentException("ttl must be positive, got " + ttl);
        }
        if (maxEntries < 1) {
            throw new IllegalArgumentException("maxEntries must be at least 1, got " + maxEntries);
        }
        this.ttl = ttl;
        this.clock = Objects.requireNonNull(clock, "clock");
        // Caffeine's own expiry frees memory; find() still checks createdAt against the clock.
        this.mappings = Caffeine.newBuilder()
                .maximumSize(maxEntries)
                .expireAfterWrite(ttl)
                .build();
    }

    @Override
    public void record(ProviderMessageTenant mapping) {
        Objects.requireNonNull(mapping, "mapping");
        Key key = new Key(mapping.providerName(), mapping.providerMessageId());
        mappings.asMap().compute(key, (k, existing) -> existing != null && isLive(existing) ? existing : mapping);
    }

    @Override
    public Optional<ProviderMessageTenant> find(String providerName, String providerMessageId) {
        if (providerName == null || providerMessageId == null) {
            return Optional.empty();
        }
        ProviderMessageTenant mapping = mappings.getIfPresent(new Key(providerName, providerMessageId));
        return mapping != null && isLive(mapping) ? Optional.of(mapping) : Optional.empty();
    }

    private boolean isLive(ProviderMessageTenant mapping) {
        return mapping.createdAt().plus(ttl).isAfter(clock.instant());
    }
}
