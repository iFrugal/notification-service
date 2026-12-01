package com.lazydevs.notification.api.delivery;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The default {@link DeliveryEventStore#addOrThrow} of a store written before
 * 1.4.0 delegates to {@code add} (DD-39).
 */
class DeliveryEventStoreDefaultsTest {

    @Test
    void addOrThrow_defaultsToAdd() {
        List<DeliveryEvent> added = new ArrayList<>();
        DeliveryEventStore store = new DeliveryEventStore() {
            @Override
            public void add(DeliveryEvent event) {
                added.add(event);
            }

            @Override
            public Optional<List<DeliveryEvent>> snapshot() {
                return Optional.of(List.copyOf(added));
            }

            @Override
            public Optional<List<DeliveryEvent>> findByProviderMessageId(String providerName,
                                                                         String providerMessageId) {
                return Optional.empty();
            }

            @Override
            public int size() {
                return added.size();
            }
        };
        DeliveryEvent event = new DeliveryEvent(Instant.now(), "ses", "m", "e", DeliveryStatus.DELIVERED, null, null);

        store.addOrThrow(event);

        assertThat(added).containsExactly(event);
    }
}
