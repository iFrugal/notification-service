package com.lazydevs.notification.store.jdbc;

import com.lazydevs.notification.api.routing.DispatchStore;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Wiring of {@link JdbcRoutingAutoConfiguration}: nothing without
 * {@code notification.routing.enabled}, the dispatch store with the JDBC store
 * type, the outbox source on its own switch, and bad table names refused at
 * startup. No database is needed.
 */
class JdbcRoutingAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JdbcStoreAutoConfiguration.class,
                    JdbcRoutingAutoConfiguration.class))
            .withUserConfiguration(DataSourceConfiguration.class);

    @Test
    void routingOff_registersNothing() {
        runner.withPropertyValues("notification.store.type=jdbc",
                        "notification.routing.source.jdbc-outbox.enabled=true",
                        "notification.routing.source.jdbc-outbox.table=app.outbox")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(DispatchStore.class);
                    assertThat(context).doesNotHaveBean(JdbcOutboxEventSource.class);
                });
    }

    @Test
    void routingOn_withJdbcStores_registersThePurgeableDispatchStore() {
        runner.withPropertyValues("notification.store.type=jdbc", "notification.routing.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).getBean(DispatchStore.class).isInstanceOf(JdbcDispatchStore.class);
                    assertThat(context.getBean(JdbcStorePurger.class).stores())
                            .hasAtLeastOneElementOfType(JdbcDispatchStore.class);
                    assertThat(context).doesNotHaveBean(JdbcOutboxEventSource.class);
                });
    }

    @Test
    void routingOn_withoutJdbcStores_leavesTheDispatchStoreToTheRoutingModule() {
        runner.withPropertyValues("notification.routing.enabled=true")
                .run(context -> assertThat(context).doesNotHaveBean(DispatchStore.class));
    }

    @Test
    void outboxSource_isConfiguredFromItsProperties_andReportsMetrics() {
        runner.withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withPropertyValues("notification.routing.enabled=true",
                        "notification.routing.source.jdbc-outbox.enabled=true",
                        "notification.routing.source.jdbc-outbox.table=app.outbox",
                        "notification.routing.source.jdbc-outbox.columns.tenant=",
                        "notification.routing.source.jdbc-outbox.consumer=shop-notifications",
                        "notification.routing.source.jdbc-outbox.owner=replica-1")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    JdbcOutboxEventSource source = context.getBean(JdbcOutboxEventSource.class);
                    assertThat(source.name()).isEqualTo("jdbc-outbox:shop-notifications");
                    JdbcOutboxSettings settings = JdbcRoutingAutoConfiguration.settings(
                            context.getBean(JdbcOutboxProperties.class));
                    assertThat(settings.tenantColumn()).isNull();
                    assertThat(settings.keyColumn()).isEqualTo("event_key");
                    assertThat(settings.eventIdPrefix()).isEqualTo("app.outbox:");
                    assertThat(settings.startFrom()).isEqualTo(JdbcOutboxSettings.StartFrom.LATEST);
                    MeterRegistry meters = context.getBean(MeterRegistry.class);
                    assertThat(meters.find("notification.routing.outbox.lag").tag("consumer", "shop-notifications")
                            .gauge()).isNotNull();
                    assertThat(meters.find("notification.routing.outbox.processed").functionCounter()).isNotNull();
                });
    }

    @Test
    void outboxGauges_bindToTheRegistryBootAutoConfigures() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JdbcStoreAutoConfiguration.class,
                        JdbcRoutingAutoConfiguration.class,
                        org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration.class,
                        org.springframework.boot.micrometer.metrics.autoconfigure.export.simple
                                .SimpleMetricsExportAutoConfiguration.class,
                        org.springframework.boot.micrometer.metrics.autoconfigure
                                .CompositeMeterRegistryAutoConfiguration.class))
                .withUserConfiguration(DataSourceConfiguration.class)
                .withPropertyValues("notification.routing.enabled=true",
                        "notification.routing.source.jdbc-outbox.enabled=true",
                        "notification.routing.source.jdbc-outbox.table=app.outbox")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    MeterRegistry meters = context.getBean(MeterRegistry.class);
                    assertThat(meters.find("notification.routing.outbox.lag").tag("consumer", "notifications")
                            .gauge()).isNotNull();
                });
    }

    @Test
    void outboxSource_refusesATableNameThatIsNotAnIdentifier() {
        runner.withPropertyValues("notification.routing.enabled=true",
                        "notification.routing.source.jdbc-outbox.enabled=true",
                        "notification.routing.source.jdbc-outbox.table=outbox; DROP TABLE x")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context).getFailure().rootCause()
                            .hasMessageContaining("notification.routing.source.jdbc-outbox.table");
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class DataSourceConfiguration {

        @Bean
        DataSource dataSource() {
            return mock(DataSource.class);
        }
    }
}
