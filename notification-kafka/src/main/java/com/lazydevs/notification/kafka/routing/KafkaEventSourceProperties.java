package com.lazydevs.notification.kafka.routing;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * The Kafka event source (DD-41), bound under
 * {@code notification.routing.source.kafka.*}. Separate from the request
 * listener of {@code notification.kafka.*}: it reads domain events, not
 * notification requests, and uses its own consumer group.
 *
 * @since 1.5.0
 */
@Data
@ConfigurationProperties(prefix = "notification.routing.source.kafka")
public class KafkaEventSourceProperties {

    /** Read events from Kafka. Needs notification.routing.enabled=true too. */
    private boolean enabled = false;

    /** Topic of the events, one JSON object per record. */
    private String topic = "notification-events";

    /** Consumer group of the router. */
    private String groupId = "notification-router";

    /** Listener threads; at most one per partition is useful. */
    private int concurrency = 1;

    /** Delay before a failed record is handled again, doubled per attempt. */
    private Duration retryBackoff = Duration.ofSeconds(1);

    /** Longest delay between attempts; keep it well under max.poll.interval.ms. */
    private Duration maxRetryBackoff = Duration.ofSeconds(30);

    /** Attempts before a failing record is given up, logged at ERROR and committed; 0 retries for ever. */
    private int maxAttempts = 0;
}
