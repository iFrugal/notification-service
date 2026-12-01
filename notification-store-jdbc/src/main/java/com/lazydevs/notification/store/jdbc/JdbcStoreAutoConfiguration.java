package com.lazydevs.notification.store.jdbc;

import com.lazydevs.notification.api.audit.NotificationAuditStore;
import com.lazydevs.notification.api.deadletter.DeadLetterStore;
import com.lazydevs.notification.api.delivery.DeliveryEventStore;
import com.lazydevs.notification.api.delivery.ProviderMessageTenantStore;
import com.lazydevs.notification.api.idempotency.IdempotencyStore;
import com.lazydevs.notification.api.push.PushDeviceRegistry;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ImportRuntimeHints;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Duration;

/**
 * Registers the JDBC-backed stores when {@code notification.store.type=jdbc}.
 *
 * <p>Ordered before {@code NotificationCoreDefaultsAutoConfiguration} so the
 * in-memory defaults, which are {@code @ConditionalOnMissingBean}, back off.
 * Each store also honours the feature flag the rest of the library uses
 * for it, and backs off when the application defines its own store.
 *
 * <p>No {@code JdbcClient} or {@code ObjectMapper} bean is exposed, so the
 * host's own beans of those types keep injecting unambiguously. The stores
 * use their own {@link JdbcStoreJson} mapper, never the host's, so the
 * stored JSON format is independent of the host's Jackson configuration.
 */
@AutoConfiguration(
        afterName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        beforeName = "com.lazydevs.notification.core.config.NotificationCoreDefaultsAutoConfiguration")
@ConditionalOnClass(JdbcClient.class)
@ConditionalOnProperty(name = "notification.store.type", havingValue = "jdbc")
@EnableConfigurationProperties(JdbcStoreProperties.class)
@ImportRuntimeHints(JdbcStoreRuntimeHints.class)
public class JdbcStoreAutoConfiguration {

    static final Duration DEFAULT_IDEMPOTENCY_TTL = Duration.ofHours(24);
    static final int DEFAULT_DEAD_LETTER_MAX_ENTRIES = 1_000;
    static final int DEFAULT_DELIVERY_EVENT_MAX_ENTRIES = 5_000;
    static final int DEFAULT_AUDIT_RETENTION_DAYS = 90;
    static final int DEFAULT_MAX_DEVICES_PER_USER = 10;
    static final Duration DEFAULT_DEVICE_STALE_AFTER = Duration.ofDays(60);
    static final Duration DEFAULT_DEVICE_PURGE_AFTER = Duration.ofDays(270);
    static final Duration DEFAULT_PROVIDER_MESSAGE_TTL = Duration.ofHours(24);

    @Bean
    @ConditionalOnMissingBean
    public JdbcStoreDataSourceResolver jdbcStoreDataSourceResolver(ListableBeanFactory beanFactory) {
        return new JdbcStoreDataSourceResolver(beanFactory);
    }

    // The per-store feature-flag conditions below may be replaced by a shared
    // @ConditionalOnStoreType condition from the core store-selector refactor.

    @Bean
    @ConditionalOnProperty(prefix = "notification.idempotency", name = "enabled",
            havingValue = "true", matchIfMissing = true)
    @ConditionalOnMissingBean(IdempotencyStore.class)
    public JdbcIdempotencyStore jdbcIdempotencyStore(JdbcStoreProperties properties,
                                                     JdbcStoreDataSourceResolver dataSources,
                                                     Environment environment) {
        Binder binder = Binder.get(environment);
        Duration ttl = binder.bind("notification.idempotency.ttl", Duration.class)
                .orElse(DEFAULT_IDEMPOTENCY_TTL);
        boolean rejectKeyReuse = binder.bind("notification.idempotency.reject-key-reuse", Boolean.class)
                .orElse(false);
        JdbcIdempotencyStore store = new JdbcIdempotencyStore(jdbcClient(properties, dataSources),
                JdbcStoreJson.create(), JdbcStoreTables.of(properties), ttl, properties.getPurge().getBatchSize(),
                rejectKeyReuse);
        // A 1.2.0 table without the fingerprint column keeps working (DD-32); with
        // reject-key-reuse the missing column fails startup with the ALTER statement.
        store.detectFingerprintColumn();
        return store;
    }

    @Bean
    @ConditionalOnProperty(prefix = "notification.dead-letter", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(DeadLetterStore.class)
    public JdbcDeadLetterStore jdbcDeadLetterStore(JdbcStoreProperties properties,
                                                   JdbcStoreDataSourceResolver dataSources,
                                                   Environment environment) {
        int maxEntries = Binder.get(environment)
                .bind("notification.dead-letter.max-entries", Integer.class)
                .orElse(DEFAULT_DEAD_LETTER_MAX_ENTRIES);
        return new JdbcDeadLetterStore(jdbcClient(properties, dataSources), JdbcStoreJson.create(),
                JdbcStoreTables.of(properties), properties.getDeadLetterRetention(), maxEntries);
    }

    @Bean
    @ConditionalOnProperty(prefix = "notification.delivery-events", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(DeliveryEventStore.class)
    public JdbcDeliveryEventStore jdbcDeliveryEventStore(JdbcStoreProperties properties,
                                                         JdbcStoreDataSourceResolver dataSources,
                                                         Environment environment) {
        int maxEntries = Binder.get(environment)
                .bind("notification.delivery-events.max-entries", Integer.class)
                .orElse(DEFAULT_DELIVERY_EVENT_MAX_ENTRIES);
        return new JdbcDeliveryEventStore(jdbcClient(properties, dataSources), JdbcStoreJson.create(),
                JdbcStoreTables.of(properties), properties.getDeliveryEventRetention(), maxEntries);
    }

    /**
     * Audit records behind the status view (DD-33), kept for
     * {@code notification.audit.retention-days} (default 90).
     */
    @Bean
    @ConditionalOnProperty(prefix = "notification.audit", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(NotificationAuditStore.class)
    public JdbcNotificationAuditStore jdbcNotificationAuditStore(JdbcStoreProperties properties,
                                                                 JdbcStoreDataSourceResolver dataSources,
                                                                 Environment environment) {
        int retentionDays = Binder.get(environment)
                .bind("notification.audit.retention-days", Integer.class)
                .orElse(DEFAULT_AUDIT_RETENTION_DAYS);
        return new JdbcNotificationAuditStore(jdbcClient(properties, dataSources), JdbcStoreJson.create(),
                JdbcStoreTables.of(properties), Duration.ofDays(retentionDays));
    }

    /**
     * The push device registry (DD-37) for {@code notification.push.devices.enabled=true}.
     * Its expired devices ({@code notification.push.devices.purge-after}, default 270 days
     * after they were last seen) are purged with the other stores.
     */
    @Bean
    @ConditionalOnProperty(prefix = "notification.push.devices", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(PushDeviceRegistry.class)
    public JdbcPushDeviceRegistry jdbcPushDeviceRegistry(JdbcStoreProperties properties,
                                                         JdbcStoreDataSourceResolver dataSources,
                                                         Environment environment) {
        Binder binder = Binder.get(environment);
        int maxDevices = binder.bind("notification.push.devices.max-devices-per-user", Integer.class)
                .orElse(DEFAULT_MAX_DEVICES_PER_USER);
        Duration staleAfter = binder.bind("notification.push.devices.stale-after", Duration.class)
                .orElse(DEFAULT_DEVICE_STALE_AFTER);
        Duration purgeAfter = binder.bind("notification.push.devices.purge-after", Duration.class)
                .orElse(DEFAULT_DEVICE_PURGE_AFTER);
        return new JdbcPushDeviceRegistry(dataSources.resolve(properties.getDatasourceBeanName()),
                JdbcStoreJson.create(), JdbcStoreTables.of(properties), maxDevices, staleAfter, purgeAfter);
    }

    /**
     * The provider message to tenant mapping behind webhook tenant resolution (DD-39),
     * for {@code notification.webhooks.tenant-resolution.enabled=true}. Rows expire
     * {@code notification.webhooks.tenant-resolution.ttl} (default one day) after the send
     * and are purged with the other stores.
     */
    @Bean
    @ConditionalOnProperty(prefix = "notification.webhooks.tenant-resolution", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(ProviderMessageTenantStore.class)
    public JdbcProviderMessageTenantStore jdbcProviderMessageTenantStore(JdbcStoreProperties properties,
                                                                         JdbcStoreDataSourceResolver dataSources,
                                                                         Environment environment) {
        Duration ttl = Binder.get(environment)
                .bind("notification.webhooks.tenant-resolution.ttl", Duration.class)
                .orElse(DEFAULT_PROVIDER_MESSAGE_TTL);
        return new JdbcProviderMessageTenantStore(jdbcClient(properties, dataSources),
                JdbcStoreTables.of(properties), ttl);
    }

    @Bean
    @ConditionalOnMissingBean
    public JdbcStorePurger jdbcStorePurger(ObjectProvider<JdbcPurgeableStore> stores,
                                           JdbcStoreProperties properties) {
        return new JdbcStorePurger(stores.orderedStream().toList(), properties.getPurge().getBatchSize());
    }

    @Bean
    @ConditionalOnProperty(prefix = "notification.store.jdbc.purge", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean
    public JdbcStorePurgeScheduler jdbcStorePurgeScheduler(JdbcStorePurger purger,
                                                           JdbcStoreProperties properties) {
        return new JdbcStorePurgeScheduler(purger, properties.getPurge().getInterval());
    }

    private static JdbcClient jdbcClient(JdbcStoreProperties properties, JdbcStoreDataSourceResolver dataSources) {
        return JdbcClient.create(dataSources.resolve(properties.getDatasourceBeanName()));
    }
}
