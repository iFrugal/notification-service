package com.lazydevs.notification.kafka.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;

import java.util.HashMap;
import java.util.Map;

/**
 * The Kafka {@link KafkaEventSource} (DD-41), active with
 * {@code notification.routing.enabled=true} and
 * {@code notification.routing.source.kafka.enabled=true}. Connection settings
 * come from Boot's {@code spring.kafka.*}; the source builds its own consumer
 * factory with string deserializers, so it neither needs nor disturbs the
 * request listener's beans.
 *
 * @since 1.5.0
 */
@AutoConfiguration(after = KafkaAutoConfiguration.class)
@ConditionalOnClass(ConcurrentMessageListenerContainer.class)
@ConditionalOnBooleanProperty("notification.routing.enabled")
@ConditionalOnBooleanProperty("notification.routing.source.kafka.enabled")
@EnableConfigurationProperties({KafkaEventSourceProperties.class, KafkaProperties.class})
public class KafkaEventSourceAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public KafkaEventSource kafkaEventSource(KafkaProperties kafka, KafkaEventSourceProperties properties) {
        Map<String, Object> config = new HashMap<>(kafka.buildConsumerProperties());
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        config.put(ConsumerConfig.GROUP_ID_CONFIG, properties.getGroupId());
        DefaultKafkaConsumerFactory<String, String> factory = new DefaultKafkaConsumerFactory<>(config,
                new StringDeserializer(), new StringDeserializer());
        return new KafkaEventSource(factory, properties, new ObjectMapper());
    }
}
