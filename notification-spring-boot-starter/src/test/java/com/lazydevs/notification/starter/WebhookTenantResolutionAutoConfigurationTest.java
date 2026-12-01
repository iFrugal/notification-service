package com.lazydevs.notification.starter;

import com.lazydevs.notification.api.delivery.DeliveryEventTenantResolver;
import com.lazydevs.notification.api.delivery.ProviderMessageTenantStore;
import com.lazydevs.notification.core.delivery.InMemoryProviderMessageTenantStore;
import com.lazydevs.notification.core.delivery.StoreDeliveryEventTenantResolver;
import com.lazydevs.notification.core.webhook.WebhookDispatcher;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * DD-39 wiring: {@code notification.webhooks.tenant-resolution.enabled}
 * registers the store of the store family and the resolver over it; an
 * application store or resolver wins.
 */
class WebhookTenantResolutionAutoConfigurationTest {

    private final WebApplicationContextRunner runner = StarterContextRunners.starterRunner()
            .withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class))
            .withUserConfiguration(MockRedis.class);

    @Test
    void off_byDefault_noStoreAndNoResolver() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(ProviderMessageTenantStore.class);
            assertThat(context).doesNotHaveBean(DeliveryEventTenantResolver.class);
            assertThat(context).hasSingleBean(WebhookDispatcher.class);
        });
    }

    @Test
    void onWithTheMemoryFamily_registersTheInMemoryStoreAndTheResolver() {
        runner.withPropertyValues("notification.webhooks.tenant-resolution.enabled=true",
                        "notification.webhooks.tenant-resolution.ttl=P7D",
                        "notification.webhooks.fail-on-listener-error=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).getBean(ProviderMessageTenantStore.class)
                            .isInstanceOf(InMemoryProviderMessageTenantStore.class);
                    assertThat(context).getBean(DeliveryEventTenantResolver.class)
                            .isInstanceOf(StoreDeliveryEventTenantResolver.class);
                });
    }

    @Test
    void onWithTheRedisFamily_failsWithoutAStore_unlessTheApplicationSuppliesOne() {
        runner.withPropertyValues("notification.webhooks.tenant-resolution.enabled=true",
                        "notification.store.type=redis")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).rootCause().hasMessageContaining(
                            "notification.webhooks.tenant-resolution.enabled=true needs a ProviderMessageTenantStore");
                });
        runner.withUserConfiguration(CustomStore.class)
                .withPropertyValues("notification.webhooks.tenant-resolution.enabled=true",
                        "notification.store.type=redis")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).getBean(ProviderMessageTenantStore.class).isSameAs(CustomStore.STORE);
                    assertThat(context).hasSingleBean(StoreDeliveryEventTenantResolver.class);
                });
    }

    @Test
    void anApplicationResolver_isUsedWithoutTheSwitch() {
        runner.withUserConfiguration(CustomResolver.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).getBean(DeliveryEventTenantResolver.class).isSameAs(CustomResolver.RESOLVER);
            assertThat(context).doesNotHaveBean(ProviderMessageTenantStore.class);
        });
    }

    @Test
    void invalidTtl_failsStartup() {
        runner.withPropertyValues("notification.webhooks.tenant-resolution.enabled=true",
                        "notification.webhooks.tenant-resolution.ttl=PT0S")
                .run(context -> assertThat(context).hasFailed());
    }

    @Configuration(proxyBeanMethods = false)
    static class MockRedis {
        @Bean
        LettuceConnectionFactory redisConnectionFactory() {
            return mock(LettuceConnectionFactory.class);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class CustomStore {
        static final ProviderMessageTenantStore STORE = mock(ProviderMessageTenantStore.class);

        @Bean
        ProviderMessageTenantStore customProviderMessageTenantStore() {
            return STORE;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class CustomResolver {
        static final DeliveryEventTenantResolver RESOLVER = (provider, messageId) -> Optional.empty();

        @Bean
        DeliveryEventTenantResolver customResolver() {
            return RESOLVER;
        }
    }
}
