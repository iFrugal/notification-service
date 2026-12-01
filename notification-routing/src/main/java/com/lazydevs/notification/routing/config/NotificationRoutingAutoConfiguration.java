package com.lazydevs.notification.routing.config;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.NotificationService;
import com.lazydevs.notification.api.routing.ChannelGate;
import com.lazydevs.notification.api.routing.DispatchStore;
import com.lazydevs.notification.api.routing.EventSource;
import com.lazydevs.notification.api.routing.RecipientResolver;
import com.lazydevs.notification.api.routing.RoutingRuleSource;
import com.lazydevs.notification.routing.EventRouter;
import com.lazydevs.notification.routing.EventSourceRunner;
import com.lazydevs.notification.routing.RoutingMetrics;
import com.lazydevs.notification.routing.RoutingRules;
import com.lazydevs.notification.routing.dispatch.DispatchAdminService;
import com.lazydevs.notification.routing.dispatch.DispatchPolicy;
import com.lazydevs.notification.routing.dispatch.Dispatcher;
import com.lazydevs.notification.routing.dispatch.DispatcherSettings;
import com.lazydevs.notification.routing.dispatch.InMemoryDispatchStore;
import com.lazydevs.notification.routing.gate.ChannelEnabledGate;
import com.lazydevs.notification.routing.gate.EventEnabledGate;
import com.lazydevs.notification.routing.gate.GatePipeline;
import com.lazydevs.notification.routing.gate.ReachableGate;
import com.lazydevs.notification.routing.metrics.MicrometerRoutingMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportRuntimeHints;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

import java.time.Clock;
import java.util.Locale;
import java.util.Optional;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Event routing and durable dispatch (DD-41, DD-43), active only with
 * {@code notification.routing.enabled=true}.
 *
 * <p>The host supplies a {@link RecipientResolver} and, optionally,
 * {@link ChannelGate}s, extra {@link RoutingRuleSource}s, {@link EventSource}s
 * and a {@link DispatchStore}. The JDBC store and the JDBC outbox source come
 * from {@code notification-store-jdbc}, whose auto-configuration runs before
 * this one so the in-memory store backs off.
 */
@AutoConfiguration(afterName = {
        "com.lazydevs.notification.core.config.NotificationCoreAutoConfiguration",
        "com.lazydevs.notification.core.config.NotificationCoreDefaultsAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration"})
@ConditionalOnBooleanProperty("notification.routing.enabled")
@EnableConfigurationProperties(RoutingProperties.class)
@ImportRuntimeHints(RoutingRuntimeHints.class)
@Slf4j
public class NotificationRoutingAutoConfiguration {

    /** Micrometer metrics when the host has a registry; processed before the outer class's fallback. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(MeterRegistry.class)
    static class RoutingMetricsConfiguration {

        @Bean
        @ConditionalOnBean(MeterRegistry.class)
        @ConditionalOnMissingBean(RoutingMetrics.class)
        RoutingMetrics micrometerRoutingMetrics(MeterRegistry registry) {
            return new MicrometerRoutingMetrics(registry);
        }
    }

    @Bean
    @ConditionalOnMissingBean(RoutingMetrics.class)
    public RoutingMetrics noopRoutingMetrics() {
        return RoutingMetrics.NOOP;
    }

    @Bean
    public PropertiesRoutingRuleSource propertiesRoutingRuleSource(RoutingProperties properties) {
        return new PropertiesRoutingRuleSource(properties);
    }

    /** Built-in gates first, then the application's gates in {@code @Order}, then {@code reachable}. */
    @Bean
    @ConditionalOnMissingBean
    public GatePipeline routingGatePipeline(RoutingProperties properties, ObjectProvider<ChannelGate> gates) {
        Map<Channel, Boolean> channels = new EnumMap<>(Channel.class);
        properties.getChannels().forEach((channel, settings) -> channels.put(channel, settings.isEnabled()));
        Map<String, Boolean> events = new LinkedHashMap<>();
        properties.getEvents().forEach((type, settings) -> events.put(type, settings.isEnabled()));
        return new GatePipeline(new ChannelEnabledGate(channels), new EventEnabledGate(events),
                gates.orderedStream().toList(), new ReachableGate());
    }

    /** Every rule of every source, validated against the gates; invalid rules fail startup. */
    @Bean
    @ConditionalOnMissingBean
    public RoutingRules routingRules(ObjectProvider<RoutingRuleSource> sources, GatePipeline gates) {
        return RoutingRules.of(sources.orderedStream().toList(), gates.nameableGateIds());
    }

    @Bean
    @ConditionalOnMissingBean(DispatchStore.class)
    public InMemoryDispatchStore inMemoryDispatchStore(RoutingProperties properties) {
        return new InMemoryDispatchStore(properties.getDispatch().getMaxEntries(), Clock.systemUTC());
    }

    @Bean
    @ConditionalOnMissingBean
    public EventRouter eventRouter(RoutingRules rules, ObjectProvider<RecipientResolver> resolver, GatePipeline gates,
                                   DispatchStore store, RoutingMetrics metrics) {
        RecipientResolver found = resolver.getIfAvailable();
        if (found == null) {
            throw new IllegalStateException("notification.routing.enabled=true needs a RecipientResolver bean:"
                    + " the application's lookup of who an event notifies on each channel.");
        }
        return new EventRouter(rules, found, gates, store, metrics);
    }

    @Bean
    @ConditionalOnMissingBean
    public EventSourceRunner eventSourceRunner(ObjectProvider<EventSource> sources, EventRouter router) {
        return new EventSourceRunner(sources.orderedStream().toList(), router);
    }

    @Bean
    @ConditionalOnBooleanProperty(name = "notification.routing.dispatch.enabled", matchIfMissing = true)
    @ConditionalOnMissingBean
    public Dispatcher notificationDispatcher(DispatchStore store, NotificationService notificationService,
                                             RoutingProperties properties, RoutingMetrics metrics,
                                             Environment environment) {
        idempotencyWarning(Binder.get(environment)).ifPresent(log::warn);
        RoutingProperties.Dispatch d = properties.getDispatch();
        return new Dispatcher(store, notificationService, policy(properties),
                new DispatcherSettings(d.getInterval(), d.getBatchSize(), d.getLease(), owner(d.getOwner()),
                        d.getCallerId()),
                metrics, Clock.systemUTC());
    }

    @Bean
    @ConditionalOnMissingBean
    public DispatchAdminService dispatchAdminService(DispatchStore store) {
        return new DispatchAdminService(store);
    }

    /**
     * The dispatcher relies on the idempotency key to stop a second send, and on a failed attempt
     * releasing its key so a retry can send again (DD-43). Anything else is worth a WARN at startup.
     */
    static Optional<String> idempotencyWarning(Binder binder) {
        boolean enabled = binder.bind("notification.idempotency.enabled", Boolean.class).orElse(true);
        if (!enabled) {
            return Optional.of("notification.routing is enabled with notification.idempotency.enabled=false: a"
                    + " dispatch whose lease runs out in the middle of a send can be sent twice (DD-43).");
        }
        String policy = binder.bind("notification.idempotency.failure-policy", String.class)
                .map(value -> value.trim().toUpperCase(Locale.ROOT).replace('-', '_'))
                .orElseGet(() -> Boolean.FALSE.equals(binder.bind("notification.idempotency.retry-after-failure",
                        Boolean.class).orElse(null)) ? "KEEP" : "RELEASE_ALL");
        if (!"RELEASE_ALL".equals(policy)) {
            return Optional.of("notification.routing is enabled with notification.idempotency.failure-policy="
                    + policy + ": a failed send keeps its idempotency key, so a retry of that dispatch cannot"
                    + " resend and the dispatch goes DEAD with " + Dispatcher.IDEMPOTENCY_POLICY_BLOCKS_RETRY
                    + ". Use RELEASE_ALL for routed sends (DD-43).");
        }
        return Optional.empty();
    }

    static DispatchPolicy policy(RoutingProperties properties) {
        RoutingProperties.Dispatch d = properties.getDispatch();
        Map<Channel, Integer> attempts = new EnumMap<>(Channel.class);
        properties.getChannels().forEach((channel, settings) -> attempts.put(channel, settings.getMaxAttempts()));
        return new DispatchPolicy(attempts, new RoutingProperties.ChannelSettings().getMaxAttempts(),
                d.getInitialDelay(), d.getMultiplier(), d.getMaxDelay(), d.getJitter(), d.getMaxRetryAfter());
    }

    static String owner(String configured) {
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        String host = System.getenv("HOSTNAME");
        String base = host == null || host.isBlank() ? "dispatcher" : host.trim();
        return base + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
