package com.lazydevs.notification.core.delivery;

import com.lazydevs.notification.api.delivery.ProviderMessageTenant;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DD-39 {@link InMemoryProviderMessageTenantStore} and the
 * {@link StoreDeliveryEventTenantResolver} over it.
 */
class InMemoryProviderMessageTenantStoreTest {

    private static final Instant T0 = Instant.parse("2026-11-26T10:00:00Z");

    private final AtomicReference<Instant> now = new AtomicReference<>(T0);
    private final Clock clock = new Clock() {
        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    };

    private final InMemoryProviderMessageTenantStore store =
            new InMemoryProviderMessageTenantStore(Duration.ofHours(1), 100, clock);

    @Test
    void recordFind_scopedByProvider_andResolvedByTheDefaultResolver() {
        store.record(new ProviderMessageTenant("ses", "m-1", "acme", T0));
        store.record(new ProviderMessageTenant("twilio", "m-1", "globex", T0));
        StoreDeliveryEventTenantResolver resolver = new StoreDeliveryEventTenantResolver(store);

        assertThat(resolver.tenantOf("ses", "m-1")).contains("acme");
        assertThat(resolver.tenantOf("twilio", "m-1")).contains("globex");
        assertThat(resolver.tenantOf("ses", "m-2")).isEmpty();
        assertThat(store.find(null, "m-1")).isEmpty();
    }

    @Test
    void aLiveMappingIsKept_anExpiredOneIsHiddenAndReplaced() {
        store.record(new ProviderMessageTenant("ses", "m-1", "acme", T0));
        store.record(new ProviderMessageTenant("ses", "m-1", "globex", T0));
        assertThat(store.find("ses", "m-1")).get().extracting(ProviderMessageTenant::tenantId).isEqualTo("acme");

        now.set(T0.plus(Duration.ofHours(1)));
        assertThat(store.find("ses", "m-1")).isEmpty();

        store.record(new ProviderMessageTenant("ses", "m-1", "globex", now.get()));
        assertThat(store.find("ses", "m-1")).get().extracting(ProviderMessageTenant::tenantId).isEqualTo("globex");
    }

    @Test
    void invalidArguments_areRejected() {
        assertThatThrownBy(() -> new InMemoryProviderMessageTenantStore(Duration.ZERO, 1, clock))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new InMemoryProviderMessageTenantStore(Duration.ofHours(1), 0, clock))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProviderMessageTenant("ses", "m-1", " ", T0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
