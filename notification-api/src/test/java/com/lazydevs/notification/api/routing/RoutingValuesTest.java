package com.lazydevs.notification.api.routing;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.model.FailureType;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Validation and copying rules of the routing value types (DD-41, DD-43). */
class RoutingValuesTest {

    private static final Instant T0 = Instant.parse("2026-01-15T10:00:00Z");

    @Test
    void event_needsIdTypeAndTime_andKeepsAnImmutablePayloadWithNulls() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("orderId", "order-42");
        payload.put("coupon", null);

        NotificationEvent event = NotificationEvent.of("evt-1", "ORDER_SHIPPED", T0, payload);
        payload.put("later", "change");

        assertThat(event.payload()).containsOnlyKeys("orderId", "coupon");
        assertThatThrownBy(() -> event.payload().put("x", 1)).isInstanceOf(UnsupportedOperationException.class);
        assertThat(NotificationEvent.of("evt-2", "T", T0, null).payload()).isEmpty();
        assertThatThrownBy(() -> NotificationEvent.of(" ", "T", T0, null)).hasMessageContaining("event id");
        assertThatThrownBy(() -> NotificationEvent.of("e", null, T0, null)).hasMessageContaining("event type");
        assertThatThrownBy(() -> NotificationEvent.of("e", "T", null, null)).hasMessageContaining("occurredAt");
    }

    @Test
    void gateResult_denyNeedsAReason_allowHasNone() {
        assertThat(GateResult.allow().allowed()).isTrue();
        assertThat(new GateResult(true, "ignored").reason()).isNull();
        assertThat(GateResult.deny("opted out").reason()).isEqualTo("opted out");
        assertThatThrownBy(() -> GateResult.deny(" ")).hasMessageContaining("deny reason");
    }

    @Test
    void dispatchFailure_describesAndCaps() {
        assertThat(new DispatchFailure(null, null, null).describe()).isEqualTo("UNKNOWN");
        assertThat(new DispatchFailure(FailureType.TRANSIENT, "SMTP_421", null).describe()).isEqualTo("SMTP_421");
        assertThat(new DispatchFailure(FailureType.TRANSIENT, null, "busy").describe()).isEqualTo("busy");
        assertThat(new DispatchFailure(FailureType.TRANSIENT, "X", "y".repeat(5000)).describe())
                .hasSize(DispatchFailure.MAX_ERROR_LENGTH).startsWith("X: y");
    }

    @Test
    void dispatchFilter_boundsThePage_andMatches() {
        assertThatThrownBy(() -> new DispatchFilter(null, null, null, null, -1, 10)).hasMessageContaining("offset");
        assertThatThrownBy(() -> new DispatchFilter(null, null, null, null, 0, 0)).hasMessageContaining("limit");
        assertThatThrownBy(() -> new DispatchFilter(null, null, null, null, 0, DispatchFilter.MAX_LIMIT + 1))
                .hasMessageContaining("limit");

        DispatchRecord record = DispatchRecord.builder().id("d1").tenantId("shop-1").eventId("evt-1")
                .eventType("ORDER_SHIPPED").channel(Channel.EMAIL).recipientKey("u-1")
                .status(DispatchStatus.DEAD).occurredAt(T0).build();
        assertThat(new DispatchFilter(DispatchStatus.DEAD, "shop-1", "ORDER_SHIPPED", " ", 0, 1).matches(record))
                .isTrue();
        assertThat(DispatchFilter.ofStatus(DispatchStatus.SENT).matches(record)).isFalse();
        assertThat(record.dispatchKey()).isEqualTo("evt-1:EMAIL:u-1");
        assertThat(record.model()).isEmpty();
        assertThat(DispatchStatus.DEAD.requeueable()).isTrue();
        assertThat(DispatchStatus.SKIPPED.requeueable()).isFalse();
        assertThat(DispatchStatus.PENDING.terminal()).isFalse();
    }
}
