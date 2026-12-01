package com.lazydevs.notification.kafka.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lazydevs.notification.api.routing.EventHandler;
import com.lazydevs.notification.api.routing.EventSource;
import com.lazydevs.notification.api.routing.NotificationEvent;
import com.lazydevs.notification.api.util.PiiMasking;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * {@link EventSource} over a Kafka topic (DD-41): one JSON event per record,
 *
 * <pre>
 * {"id": "evt-1", "type": "ORDER_SHIPPED", "tenantId": "shop-1", "key": "order-42",
 *  "occurredAt": "2026-01-15T10:00:00Z", "payload": {"orderId": "order-42"}}
 * </pre>
 *
 * Only {@code type} is required: a missing {@code id} becomes
 * {@code kafka:<topic>:<partition>:<offset>} (stable across redelivery), a
 * missing {@code tenantId} the {@code X-Tenant-Id} header, a missing
 * {@code key} the record key, and a missing {@code occurredAt} the record
 * timestamp.
 *
 * <p>Records are acknowledged one by one, after the handler returned. A
 * handler failure is retried with exponential backoff by re-seeking the
 * record, so the other partitions go on while that partition waits. A record
 * that is not a readable event is logged and skipped at once; with
 * {@code max-attempts} set, so is a record that keeps failing. Records of a
 * type the handler does not route are acknowledged without calling it.
 *
 * @since 1.5.0
 */
@Slf4j
public class KafkaEventSource implements EventSource {

    /** Header that carries the tenant when the event does not. */
    public static final String TENANT_HEADER = "X-Tenant-Id";

    private final ConsumerFactory<String, String> consumerFactory;
    private final KafkaEventSourceProperties properties;
    private final ObjectMapper json;
    private ConcurrentMessageListenerContainer<String, String> container;

    public KafkaEventSource(ConsumerFactory<String, String> consumerFactory, KafkaEventSourceProperties properties,
                            ObjectMapper json) {
        this.consumerFactory = Objects.requireNonNull(consumerFactory, "consumerFactory");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.json = Objects.requireNonNull(json, "json");
    }

    @Override
    public String name() {
        return "kafka:" + properties.getTopic();
    }

    @Override
    public synchronized void start(EventHandler handler) {
        Objects.requireNonNull(handler, "handler");
        if (container != null) {
            return;
        }
        ContainerProperties containerProperties = new ContainerProperties(properties.getTopic());
        containerProperties.setGroupId(properties.getGroupId());
        containerProperties.setAckMode(ContainerProperties.AckMode.RECORD);
        containerProperties.setMessageListener((MessageListener<String, String>) message -> deliver(message, handler));
        ConcurrentMessageListenerContainer<String, String> created =
                new ConcurrentMessageListenerContainer<>(consumerFactory, containerProperties);
        created.setConcurrency(Math.max(1, properties.getConcurrency()));
        created.setCommonErrorHandler(errorHandler());
        created.setBeanName("notificationRoutingKafkaSource");
        created.start();
        container = created;
    }

    @Override
    public synchronized void stop() {
        if (container != null) {
            container.stop();
            container = null;
        }
    }

    DefaultErrorHandler errorHandler() {
        DefaultErrorHandler handler = new DefaultErrorHandler((message, failure) ->
                log.error("Kafka event given up: topic={}, partition={}, offset={}: {}", message.topic(),
                        message.partition(), message.offset(), PiiMasking.redact(rootMessage(failure))),
                backOff());
        handler.addNotRetryableExceptions(UnreadableEventException.class);
        return handler;
    }

    BackOff backOff() {
        long initial = properties.getRetryBackoff().toMillis();
        long max = properties.getMaxRetryBackoff().toMillis();
        if (properties.getMaxAttempts() > 0) {
            ExponentialBackOffWithMaxRetries limited =
                    new ExponentialBackOffWithMaxRetries(properties.getMaxAttempts() - 1);
            limited.setInitialInterval(initial);
            limited.setMultiplier(2.0);
            limited.setMaxInterval(max);
            return limited;
        }
        ExponentialBackOff forever = new ExponentialBackOff(initial, 2.0);
        forever.setMaxInterval(max);
        return forever;
    }

    /**
     * Hand one record to the handler. Returns normally when the record is done
     * (handled, or of a type the handler does not route).
     *
     * @throws UnreadableEventException when the record is not an event; not retried
     * @throws EventHandlingException   when the handler failed; retried
     */
    void deliver(ConsumerRecord<String, String> message, EventHandler handler) {
        NotificationEvent event = toEvent(message);
        Optional<Set<String>> types = handler.eventTypes();
        if (types.isPresent() && !types.get().contains(event.type())) {
            return;
        }
        try {
            handler.handle(event);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EventHandlingException(event.id(), e);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable e) { // NOSONAR - an Error is retried like an exception, never left to the container
            throw new EventHandlingException(event.id(), e);
        }
    }

    NotificationEvent toEvent(ConsumerRecord<String, String> message) {
        JsonNode node;
        try {
            node = message.value() == null ? null : json.readTree(message.value());
        } catch (Exception e) {
            throw new UnreadableEventException(message, "the value is not JSON");
        }
        if (!(node instanceof ObjectNode object)) {
            throw new UnreadableEventException(message, "the value is not a JSON object");
        }
        String type = text(object, "type");
        if (type == null) {
            throw new UnreadableEventException(message, "the event has no type");
        }
        String id = text(object, "id");
        String tenant = text(object, "tenantId");
        String key = text(object, "key");
        Map<String, Object> payload;
        JsonNode payloadNode = object.get("payload");
        if (payloadNode == null || payloadNode.isNull()) {
            payload = Map.of();
        } else if (payloadNode.isObject()) {
            payload = json.convertValue(payloadNode, ObjectMapperTypes.MAP);
        } else {
            throw new UnreadableEventException(message, "the payload is not a JSON object");
        }
        return new NotificationEvent(
                id != null ? id : "kafka:" + message.topic() + ":" + message.partition() + ":" + message.offset(),
                type,
                tenant != null ? tenant : header(message, TENANT_HEADER),
                key != null ? key : blankToNull(message.key()),
                occurredAt(object, message),
                payload);
    }

    private static Instant occurredAt(ObjectNode object, ConsumerRecord<String, String> message) {
        JsonNode value = object.get("occurredAt");
        if (value != null && value.isNumber()) {
            return Instant.ofEpochMilli(value.asLong());
        }
        if (value != null && value.isTextual()) {
            try {
                return Instant.parse(value.asText());
            } catch (DateTimeParseException e) {
                throw new UnreadableEventException(message, "occurredAt is not an ISO-8601 instant");
            }
        }
        return message.timestamp() >= 0 ? Instant.ofEpochMilli(message.timestamp()) : Instant.now();
    }

    private static String text(ObjectNode object, String field) {
        JsonNode value = object.get(field);
        return value == null || value.isNull() ? null : blankToNull(value.asText());
    }

    private static String header(ConsumerRecord<String, String> message, String name) {
        Header header = message.headers().lastHeader(name);
        return header == null || header.value() == null ? null
                : blankToNull(new String(header.value(), StandardCharsets.UTF_8));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String rootMessage(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.toString();
    }


    /** A record that can never become an event; skipped without retry. */
    static final class UnreadableEventException extends RuntimeException {

        UnreadableEventException(ConsumerRecord<?, ?> message, String reason) {
            super("Kafka record " + message.topic() + "/" + message.partition() + "@" + message.offset()
                    + " is not a readable event: " + reason);
        }
    }

    /** The handler failed; the record is retried after a backoff. */
    static final class EventHandlingException extends RuntimeException {

        EventHandlingException(String eventId, Throwable cause) {
            super("Handling event " + eventId + " failed", cause);
        }
    }

    private static final class ObjectMapperTypes {
        static final com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>> MAP =
                new com.fasterxml.jackson.core.type.TypeReference<>() {
                };

        private ObjectMapperTypes() {
        }
    }
}
