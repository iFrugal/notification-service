package com.lazydevs.notification.api.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.NotificationStatus;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DD-39 additions to {@link NotificationView}: {@code providerSentAt} and
 * {@code readAt}, the 1.3 constructor, and JSON that omits them when unknown.
 */
class NotificationViewDeliveryTimesTest {

    private static final Instant NOW = Instant.parse("2026-03-01T10:00:00Z");

    private final ObjectMapper json = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @Test
    void oldArityConstructor_leavesTheNewTimesNull_andJsonOmitsThem() throws Exception {
        NotificationView view = new NotificationView("r", "t", null, null, null, Channel.EMAIL, "T", null, null,
                1, null, NotificationStatus.SENT, null, null, null, "m", NOW, NOW, NOW, null, NOW, "DELIVERED", NOW);

        assertThat(view.providerSentAt()).isNull();
        assertThat(view.readAt()).isNull();
        String body = json.writeValueAsString(view);
        assertThat(body).doesNotContain("providerSentAt").doesNotContain("readAt").contains("\"deliveredAt\"");
    }

    @Test
    void newTimes_areSerialisedWhenKnown() throws Exception {
        NotificationView view = new NotificationView("r", "t", null, null, null, Channel.WHATSAPP, "T", null, null,
                1, null, NotificationStatus.SENT, null, null, null, "m", NOW, NOW, NOW.plusSeconds(2), null, NOW,
                "READ", NOW.plusSeconds(3), NOW.plusSeconds(1), NOW.plusSeconds(3));

        String body = json.writeValueAsString(view);
        assertThat(body).contains("\"providerSentAt\":\"2026-03-01T10:00:01Z\"")
                .contains("\"readAt\":\"2026-03-01T10:00:03Z\"");
    }
}
