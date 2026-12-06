package com.lazydevs.notification.channel.whatsapp.meta;

import com.lazydevs.notification.api.exception.ProviderConfigurationException;
import com.lazydevs.notification.core.config.NotificationProperties;
import com.lazydevs.notification.core.config.NotificationProperties.ChannelConfig;
import com.lazydevs.notification.core.config.NotificationProperties.ProviderConfig;
import com.lazydevs.notification.core.config.NotificationProperties.TenantConfig;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DD-45: which account and token the default resolver finds for a tenant.
 */
class PropertiesMetaTemplateConnectionResolverTest {

    private final NotificationProperties properties = new NotificationProperties();

    private ChannelConfig whatsapp(String tenant) {
        TenantConfig config = properties.getTenants().computeIfAbsent(tenant, t -> new TenantConfig());
        return config.getChannels().computeIfAbsent("whatsapp", c -> new ChannelConfig());
    }

    private static ProviderConfig provider(Map<String, Object> props) {
        ProviderConfig provider = new ProviderConfig();
        provider.setProperties(new LinkedHashMap<>(props));
        return provider;
    }

    private static Map<String, Object> staticProps(String waba) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("access-token", "token-1");
        props.put("phone-number-id", "100000000000001");
        if (waba != null) {
            props.put("waba-id", waba);
        }
        return props;
    }

    @Test
    void staticPropertiesWithAWabaIdConnect() {
        Map<String, Object> props = staticProps("200000000000002");
        props.put("base-url", "http://127.0.0.1:9");
        props.put("api-version", "v24.0");
        props.put("timeout", "3s");
        whatsapp("default").getProviders().put("meta", provider(props));
        PropertiesMetaTemplateConnectionResolver resolver = new PropertiesMetaTemplateConnectionResolver(properties,
                null);

        MetaTemplateConnection connection = resolver.resolve(null).orElseThrow();

        assertThat(connection.baseUrl()).isEqualTo(URI.create("http://127.0.0.1:9"));
        assertThat(connection.apiVersion()).isEqualTo("v24.0");
        assertThat(connection.timeout()).isEqualTo(Duration.ofSeconds(3));
        assertThat(connection.accessToken()).isEqualTo("token-1");
        assertThat(connection.businessAccountId()).isEqualTo("200000000000002");
        assertThat(resolver.resolve("default")).contains(connection);
        assertThat(resolver.resolve("acme")).as("no fallback configured").isEmpty();
    }

    @Test
    void withoutAWabaIdOrCredentialsTheTenantIsNotConnected() {
        whatsapp("default").getProviders().put("meta", provider(staticProps(null)));
        whatsapp("acme").getProviders().put("meta", provider(Map.of("waba-id", "200000000000002")));
        PropertiesMetaTemplateConnectionResolver resolver = new PropertiesMetaTemplateConnectionResolver(properties,
                null);

        assertThat(resolver.resolve(null)).isEmpty();
        assertThat(resolver.resolve("acme")).as("a WABA id without a token").isEmpty();
    }

    @Test
    void anUnconfiguredTenantUsesTheDefaultTenantOnlyWithTheFallback() {
        whatsapp("default").getProviders().put("meta", provider(staticProps("200000000000002")));
        PropertiesMetaTemplateConnectionResolver resolver = new PropertiesMetaTemplateConnectionResolver(properties,
                null);
        assertThat(resolver.resolve("acme")).isEmpty();

        properties.getTenantFallback().setEnabled(true);
        assertThat(resolver.resolve("acme")).isPresent();
    }

    @Test
    void theCredentialsProviderSuppliesTheTokenAndItsWabaIdWins() {
        whatsapp("acme").getProviders().put("meta", provider(Map.of("waba-id", "300000000000003")));
        List<String> asked = new CopyOnWriteArrayList<>();
        PropertiesMetaTemplateConnectionResolver withWaba = new PropertiesMetaTemplateConnectionResolver(properties,
                tenant -> {
                    asked.add(tenant);
                    return new MetaCredentials("vault-token", "100000000000042", "400000000000004");
                });
        PropertiesMetaTemplateConnectionResolver withoutWaba = new PropertiesMetaTemplateConnectionResolver(
                properties, tenant -> new MetaCredentials("vault-token", "100000000000042"));

        assertThat(withWaba.resolve("acme").orElseThrow().businessAccountId()).isEqualTo("400000000000004");
        assertThat(withWaba.resolve("acme").orElseThrow().accessToken()).isEqualTo("vault-token");
        assertThat(asked).containsOnly("acme");
        assertThat(withoutWaba.resolve("acme").orElseThrow().businessAccountId())
                .as("the property when the credentials have none").isEqualTo("300000000000003");
    }

    @Test
    void picksTheMetaProviderByNameBeanNameOrClassName_preferringTheDefault() {
        ChannelConfig channel = whatsapp("default");
        ProviderConfig other = provider(staticProps("500000000000005"));
        other.setFqcn("com.example.OtherWhatsAppProvider");
        channel.getProviders().put("other", other);
        ProviderConfig byBean = provider(staticProps("600000000000006"));
        byBean.setBeanName(MetaWhatsAppProviderAutoConfiguration.BEAN_NAME);
        channel.getProviders().put("primary", byBean);
        ProviderConfig byClass = provider(staticProps("700000000000007"));
        byClass.setFqcn(MetaWhatsAppProvider.class.getName());
        byClass.setDefault(true);
        channel.getProviders().put("secondary", byClass);
        PropertiesMetaTemplateConnectionResolver resolver = new PropertiesMetaTemplateConnectionResolver(properties,
                null);

        assertThat(resolver.resolve(null).orElseThrow().businessAccountId()).isEqualTo("700000000000007");
        byClass.setDefault(false);
        assertThat(resolver.resolve(null).orElseThrow().businessAccountId())
                .as("the first Meta provider when the default is not Meta").isEqualTo("600000000000006");
        assertThat(PropertiesMetaTemplateConnectionResolver.isMeta("meta", new ProviderConfig())).isTrue();
        assertThat(PropertiesMetaTemplateConnectionResolver.isMeta("other", new ProviderConfig())).isFalse();
        assertThat(PropertiesMetaTemplateConnectionResolver.isMeta("meta", null)).isFalse();
    }

    @Test
    void aDisabledChannelOrNoMetaProviderIsNotConnected_andChannelConfigIsMergedUnderTheProvider() {
        ChannelConfig channel = whatsapp("default");
        channel.getConfig().put("waba-id", "800000000000008");
        channel.getProviders().put("meta", provider(staticProps(null)));
        PropertiesMetaTemplateConnectionResolver resolver = new PropertiesMetaTemplateConnectionResolver(properties,
                null);
        assertThat(resolver.resolve(null).orElseThrow().businessAccountId()).isEqualTo("800000000000008");

        channel.setEnabled(false);
        assertThat(resolver.resolve(null)).isEmpty();
        channel.setEnabled(true);
        channel.getProviders().clear();
        assertThat(resolver.resolve(null)).isEmpty();
    }

    @Test
    void invalidSettingsFailSoTheSourceReportsThemAsUnavailable() {
        Map<String, Object> props = staticProps("200000000000002");
        props.put("base-url", "http://example.com");
        whatsapp("default").getProviders().put("meta", provider(props));
        PropertiesMetaTemplateConnectionResolver resolver = new PropertiesMetaTemplateConnectionResolver(properties,
                null);

        assertThatThrownBy(() -> resolver.resolve(null)).isInstanceOf(ProviderConfigurationException.class);
        assertThat(resolver.toString()).contains("properties");
    }
}
