package com.lazydevs.notification.store.jdbc;

import com.lazydevs.notification.api.routing.DispatchStore;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * JDBC pieces of event routing (DD-42, DD-43), active with
 * {@code notification.routing.enabled=true}:
 * <ul>
 *   <li>{@link JdbcDispatchStore} when {@code notification.store.type=jdbc}, purged
 *       with the other stores ({@code notification.routing.dispatch.retention},
 *       default 30 days);</li>
 *   <li>{@link JdbcOutboxEventSource} when
 *       {@code notification.routing.source.jdbc-outbox.enabled=true}, whatever the
 *       store type, with outbox lag gauges when the host has Micrometer.</li>
 * </ul>
 * Ordered before the routing module's auto-configuration so its in-memory
 * store backs off.
 *
 * @since 1.5.0
 */
@AutoConfiguration(
        afterName = {"org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
                "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration"},
        beforeName = "com.lazydevs.notification.routing.config.NotificationRoutingAutoConfiguration")
@ConditionalOnClass({JdbcClient.class, DispatchStore.class})
@ConditionalOnBooleanProperty("notification.routing.enabled")
@EnableConfigurationProperties({JdbcStoreProperties.class, JdbcOutboxProperties.class})
public class JdbcRoutingAutoConfiguration {

    static final Duration DEFAULT_DISPATCH_RETENTION = Duration.ofDays(30);

    @Bean
    @ConditionalOnProperty(name = "notification.store.type", havingValue = "jdbc")
    @ConditionalOnMissingBean(DispatchStore.class)
    public JdbcDispatchStore jdbcDispatchStore(JdbcStoreProperties properties, ListableBeanFactory beanFactory,
                                               Environment environment) {
        Duration retention = Binder.get(environment)
                .bind("notification.routing.dispatch.retention", Duration.class)
                .orElse(DEFAULT_DISPATCH_RETENTION);
        return new JdbcDispatchStore(new JdbcStoreDataSourceResolver(beanFactory)
                .resolve(properties.getDatasourceBeanName()), JdbcStoreJson.create(),
                JdbcStoreTables.of(properties), retention);
    }

    @Bean
    @ConditionalOnBooleanProperty("notification.routing.source.jdbc-outbox.enabled")
    @ConditionalOnMissingBean
    public JdbcOutboxEventSource jdbcOutboxEventSource(JdbcOutboxProperties outbox, JdbcStoreProperties store,
                                                       ListableBeanFactory beanFactory) {
        String dataSource = outbox.getDatasourceBeanName() != null && !outbox.getDatasourceBeanName().isBlank()
                ? outbox.getDatasourceBeanName() : store.getDatasourceBeanName();
        return new JdbcOutboxEventSource(new JdbcStoreDataSourceResolver(beanFactory).resolve(dataSource),
                JdbcStoreJson.create(), JdbcStoreTables.of(store), settings(outbox));
    }

    static JdbcOutboxSettings settings(JdbcOutboxProperties p) {
        JdbcOutboxProperties.Columns c = p.getColumns();
        return new JdbcOutboxSettings(p.getTable(), c.getId(), c.getType(), c.getKey(), c.getTenant(),
                c.getPayload(), c.getCreatedAt(), p.getConsumer(), owner(p.getOwner()), p.getPollInterval(),
                p.getBatchSize(), p.getLease(), p.getRetryBackoff(), p.getMaxRetryBackoff(), p.getMaxAttempts(),
                p.getEventIdPrefix(), p.getStartFrom(), p.getWatermarkDelay(), p.getHorizonColumn());
    }

    static String owner(String configured) {
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        String host = System.getenv("HOSTNAME");
        return (host == null || host.isBlank() ? "outbox" : host.trim()) + "-"
                + UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * Outbox gauges and counters per consumer:
     * {@code notification.routing.outbox.lag} (seconds since the oldest unprocessed
     * routed row was written), {@code notification.routing.outbox.pending} (capped),
     * {@code notification.routing.outbox.processed}, {@code .retried} and
     * {@code .given-up}.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(MeterRegistry.class)
    static class OutboxMetricsConfiguration {

        /**
         * No {@code @ConditionalOnBean(MeterRegistry)}: the registry may be defined by an
         * auto-configuration processed later; the binder looks it up once every singleton exists.
         */
        @Bean
        SmartInitializingSingleton jdbcOutboxMetricsBinder(ObjectProvider<MeterRegistry> registry,
                                                           ObjectProvider<JdbcOutboxEventSource> sources) {
            return () -> {
                MeterRegistry meters = registry.getIfAvailable();
                if (meters == null) {
                    return;
                }
                List<JdbcOutboxEventSource> all = sources.orderedStream().toList();
                for (JdbcOutboxEventSource source : all) {
                    bind(meters, source);
                }
            };
        }

        static void bind(MeterRegistry meters, JdbcOutboxEventSource source) {
            String consumer = source.consumer();
            Gauge.builder("notification.routing.outbox.lag", source, s -> s.stats().oldestPendingAge() / 1000.0)
                    .tag("consumer", consumer).baseUnit("seconds")
                    .description("Age of the oldest unprocessed routed outbox row").register(meters);
            Gauge.builder("notification.routing.outbox.pending", source, s -> s.stats().pending())
                    .tag("consumer", consumer)
                    .description("Unprocessed routed outbox rows above the watermark, counted up to "
                            + JdbcOutboxEventSource.LAG_SCAN_CAP).register(meters);
            FunctionCounter.builder("notification.routing.outbox.processed", source, s -> s.stats().processed())
                    .tag("consumer", consumer).register(meters);
            FunctionCounter.builder("notification.routing.outbox.retried", source, s -> s.stats().retried())
                    .tag("consumer", consumer).register(meters);
            FunctionCounter.builder("notification.routing.outbox.given-up", source, s -> s.stats().givenUp())
                    .tag("consumer", consumer).register(meters);
        }
    }
}
