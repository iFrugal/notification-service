package com.lazydevs.notification.starter;

import com.lazydevs.notification.kafka.NotificationKafkaListener;
import com.lazydevs.notification.kafka.routing.KafkaEventSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Kafka event source (DD-41) registers only with both
 * {@code notification.routing.enabled} and
 * {@code notification.routing.source.kafka.enabled}, and lives next to the
 * request listener without touching its beans. Nothing reaches a broker:
 * the source starts only when the routing module starts it.
 */
class KafkaEventSourceAutoConfigurationTest {

    private final ApplicationContextRunner runner = StarterContextRunners.starterNonWebRunner()
            .withConfiguration(AutoConfigurations.of(KafkaAutoConfiguration.class))
            .withUserConfiguration(NotificationKafkaAutoConfigurationTest.KafkaTestConfiguration.class);

    @Test
    void needsBothSwitches() {
        runner.withPropertyValues("notification.routing.source.kafka.enabled=true")
                .run(context -> assertThat(context).doesNotHaveBean(KafkaEventSource.class));
        runner.withPropertyValues("notification.routing.enabled=true")
                .run(context -> assertThat(context).doesNotHaveBean(KafkaEventSource.class));
    }

    @Test
    void bothSwitches_registerTheSource_besideTheRequestListener() {
        runner.withPropertyValues("notification.routing.enabled=true",
                        "notification.routing.source.kafka.enabled=true",
                        "notification.routing.source.kafka.topic=shop-events",
                        "notification.kafka.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(KafkaEventSource.class).name()).isEqualTo("kafka:shop-events");
                    assertThat(context).hasSingleBean(NotificationKafkaListener.class);
                    assertThat(context).hasBean("consumerFactory");
                });
    }
}
