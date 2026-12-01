package com.lazydevs.notification.core.service;

import com.lazydevs.notification.api.delivery.DeliveryEvent;
import com.lazydevs.notification.api.delivery.DeliveryStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The precedence of {@link NotificationViews#latest(List)} (DD-39): tier,
 * then timestamp, then rank within the tier, then provider event id, then
 * reason; independent of the order the store returns events in.
 */
class NotificationViewsTest {

    private static final Instant T0 = Instant.parse("2026-11-26T10:00:00Z");

    private static DeliveryEvent event(int second, DeliveryStatus status, String eventId) {
        return new DeliveryEvent(T0.plusSeconds(second), "p", "m", eventId, status, null, null);
    }

    @Test
    void noEvents_noStatus() {
        assertThat(NotificationViews.latest(List.of())).isEmpty();
    }

    @ParameterizedTest(name = "{0}@{1} then {2}@{3} -> {4}")
    @CsvSource({
            // A failure never replaces DELIVERED or READ, whatever its time.
            "DELIVERED, 0, BOUNCED, 10, DELIVERED",
            "DELIVERED, 0, FAILED_AT_PROVIDER, 10, DELIVERED",
            "DELIVERED, 0, COMPLAINED, 10, DELIVERED",
            "READ, 0, BOUNCED, 10, READ",
            // READ before DELIVERED, by arrival or by time, stays READ.
            "READ, 0, DELIVERED, 10, READ",
            // A failure replaces SENT and UNKNOWN, before or after it.
            "SENT, 0, BOUNCED, 10, BOUNCED",
            "BOUNCED, 0, SENT, 10, BOUNCED",
            "UNKNOWN, 10, FAILED_AT_PROVIDER, 0, FAILED_AT_PROVIDER",
            // Same tier: the later one.
            "BOUNCED, 0, COMPLAINED, 10, COMPLAINED",
            "SENT, 0, UNKNOWN, 10, UNKNOWN",
            "UNKNOWN, 0, SENT, 10, SENT",
            // Same tier and same time: the rank within the tier.
            "COMPLAINED, 0, BOUNCED, 0, BOUNCED",
            "FAILED_AT_PROVIDER, 0, COMPLAINED, 0, FAILED_AT_PROVIDER",
            "UNKNOWN, 0, SENT, 0, SENT",
            "DELIVERED, 0, SENT, 0, DELIVERED",
    })
    void precedence(DeliveryStatus first, int firstAt, DeliveryStatus second, int secondAt,
                    DeliveryStatus expected) {
        List<DeliveryEvent> events = List.of(event(firstAt, first, "a"), event(secondAt, second, "b"));

        assertThat(NotificationViews.latest(events)).get().extracting(DeliveryEvent::status).isEqualTo(expected);
        assertThat(NotificationViews.latest(events.reversed())).get().extracting(DeliveryEvent::status)
                .isEqualTo(expected);
    }

    @Test
    void fullTie_isBrokenByEventIdThenReason_missingCountsAsLeast() {
        DeliveryEvent noId = new DeliveryEvent(T0, "p", "m", null, DeliveryStatus.DELIVERED, "z", null);
        DeliveryEvent idA = new DeliveryEvent(T0, "p", "m", "a", DeliveryStatus.DELIVERED, null, null);
        DeliveryEvent idAReasonX = new DeliveryEvent(T0, "p", "m", "a", DeliveryStatus.DELIVERED, "x", null);

        assertThat(NotificationViews.latest(List.of(noId, idA))).contains(idA);
        assertThat(NotificationViews.latest(List.of(idAReasonX, idA))).contains(idAReasonX);
        assertThat(NotificationViews.latest(List.of(idA, idAReasonX))).contains(idAReasonX);
    }

    @Test
    void result_doesNotDependOnTheOrderOfTheEvents() {
        List<DeliveryEvent> events = new ArrayList<>(List.of(
                event(0, DeliveryStatus.SENT, "e1"),
                event(5, DeliveryStatus.READ, "e2"),
                event(5, DeliveryStatus.READ, "e3"),
                event(2, DeliveryStatus.DELIVERED, "e4"),
                event(9, DeliveryStatus.BOUNCED, "e5"),
                event(9, DeliveryStatus.UNKNOWN, "e6")));
        DeliveryEvent expected = events.get(2);
        for (int i = 0; i < events.size(); i++) {
            Collections.rotate(events, 1);
            assertThat(NotificationViews.latest(events)).contains(expected);
            assertThat(NotificationViews.latest(events.reversed())).contains(expected);
        }
    }
}
