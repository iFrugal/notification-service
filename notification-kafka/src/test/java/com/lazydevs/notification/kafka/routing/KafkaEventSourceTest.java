package com.lazydevs.notification.kafka.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lazydevs.notification.api.routing.EventHandler;
import com.lazydevs.notification.api.routing.NotificationEvent;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.util.backoff.BackOffExecution;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Record handling of {@link KafkaEventSource} (DD-41) without a broker: the
 * event fields and their fallbacks, type filtering, which failures are
 * retried, and the backoff.
 */
class KafkaEventSourceTest {

    private static final long TIMESTAMP = Instant.parse("2026-01-15T10:00:00Z").toEpochMilli();

    @SuppressWarnings("unchecked")
    private final KafkaEventSource source = new KafkaEventSource(mock(ConsumerFactory.class),
            new KafkaEventSourceProperties(), new ObjectMapper());
    private final List<NotificationEvent> handled = new ArrayList<>();

    private static ConsumerRecord<String, String> record(String key, String value, String tenantHeader) {
        RecordHeaders headers = new RecordHeaders();
        if (tenantHeader != null) {
            headers.add(KafkaEventSource.TENANT_HEADER, tenantHeader.getBytes(StandardCharsets.UTF_8));
        }
        return new ConsumerRecord<>("shop-events", 3, 42L, TIMESTAMP, TimestampType.CREATE_TIME, -1, -1, key, value,
                headers, Optional.empty());
    }

    @Test
    void fullEvent_isReadAsWritten() {
        NotificationEvent event = source.toEvent(record("order-42", """
                {"id": "evt-1", "type": "ORDER_SHIPPED", "tenantId": "shop-1", "key": "order-42",
                 "occurredAt": "2026-01-15T09:00:00Z", "payload": {"orderId": "order-42", "items": [1, 2]}}""",
                "other"));

        assertThat(event.id()).isEqualTo("evt-1");
        assertThat(event.type()).isEqualTo("ORDER_SHIPPED");
        assertThat(event.tenantId()).isEqualTo("shop-1");
        assertThat(event.key()).isEqualTo("order-42");
        assertThat(event.occurredAt()).isEqualTo(Instant.parse("2026-01-15T09:00:00Z"));
        assertThat(event.payload()).containsEntry("orderId", "order-42").containsEntry("items", List.of(1, 2));
    }

    @Test
    void missingFields_fallBackToTheRecord() {
        NotificationEvent event = source.toEvent(record("order-42", "{\"type\": \"ORDER_SHIPPED\"}", "shop-1"));

        assertThat(event.id()).isEqualTo("kafka:shop-events:3:42");
        assertThat(event.tenantId()).isEqualTo("shop-1");
        assertThat(event.key()).isEqualTo("order-42");
        assertThat(event.occurredAt()).isEqualTo(Instant.ofEpochMilli(TIMESTAMP));
        assertThat(event.payload()).isEmpty();
        assertThat(source.toEvent(record(null, "{\"type\": \"T\", \"occurredAt\": 5}", null)).occurredAt())
                .isEqualTo(Instant.ofEpochMilli(5));
    }

    @Test
    void unreadableRecords_areNotRetryable() {
        for (String value : new String[]{"not json", "[1]", "{\"id\": \"e\"}", "{\"type\": \"T\", \"payload\": 3}",
                "{\"type\": \"T\", \"occurredAt\": \"yesterday\"}", null}) {
            assertThatThrownBy(() -> source.deliver(record(null, value, null), handled::add))
                    .as(value).isInstanceOf(KafkaEventSource.UnreadableEventException.class)
                    .hasMessageContaining("shop-events/3@42");
        }
        assertThat(source.errorHandler()).isNotNull();
        assertThat(handled).isEmpty();
    }

    @Test
    void handlerFailure_isThrownForRetry_andSuccessReturns() {
        EventHandler failing = event -> {
            throw new IllegalStateException("directory unavailable");
        };

        assertThatThrownBy(() -> source.deliver(record(null, "{\"type\": \"ORDER_SHIPPED\"}", null), failing))
                .isInstanceOf(KafkaEventSource.EventHandlingException.class)
                .hasRootCauseMessage("directory unavailable");
        source.deliver(record(null, "{\"type\": \"ORDER_SHIPPED\"}", null), handled::add);
        assertThat(handled).hasSize(1);
    }

    @Test
    void anErrorFromTheHandler_isThrownForRetry_likeAnException() {
        EventHandler linkage = event -> {
            throw new NoClassDefFoundError("com/example/Missing");
        };

        assertThatThrownBy(() -> source.deliver(record(null, "{\"type\": \"ORDER_SHIPPED\"}", null), linkage))
                .isInstanceOf(KafkaEventSource.EventHandlingException.class)
                .hasCauseInstanceOf(NoClassDefFoundError.class);
    }

    @Test
    void typesTheHandlerDoesNotRoute_areAcknowledgedWithoutCallingIt() {
        EventHandler routed = new EventHandler() {
            @Override
            public void handle(NotificationEvent event) {
                handled.add(event);
            }

            @Override
            public Optional<Set<String>> eventTypes() {
                return Optional.of(Set.of("ORDER_SHIPPED"));
            }
        };

        source.deliver(record(null, "{\"type\": \"INVENTORY_COUNTED\"}", null), routed);
        source.deliver(record(null, "{\"type\": \"ORDER_SHIPPED\"}", null), routed);

        assertThat(handled).extracting(NotificationEvent::type).containsExactly("ORDER_SHIPPED");
    }

    @Test
    void backOff_isExponential_cappedAndBoundedByMaxAttempts() {
        KafkaEventSourceProperties properties = new KafkaEventSourceProperties();
        properties.setRetryBackoff(Duration.ofSeconds(1));
        properties.setMaxRetryBackoff(Duration.ofSeconds(3));
        properties.setMaxAttempts(3);
        @SuppressWarnings("unchecked")
        KafkaEventSource bounded = new KafkaEventSource(mock(ConsumerFactory.class), properties, new ObjectMapper());

        BackOffExecution execution = bounded.backOff().start();
        assertThat(List.of(execution.nextBackOff(), execution.nextBackOff(), execution.nextBackOff()))
                .containsExactly(1000L, 2000L, BackOffExecution.STOP);

        BackOffExecution forever = source.backOff().start();
        for (int i = 0; i < 20; i++) {
            assertThat(forever.nextBackOff()).isNotEqualTo(BackOffExecution.STOP).isLessThanOrEqualTo(30_000L);
        }
    }
}
