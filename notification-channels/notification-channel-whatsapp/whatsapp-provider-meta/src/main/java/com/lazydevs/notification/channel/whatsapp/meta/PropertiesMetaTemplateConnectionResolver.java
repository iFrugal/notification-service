package com.lazydevs.notification.channel.whatsapp.meta;

import com.lazydevs.notification.core.config.NotificationProperties;
import com.lazydevs.notification.core.config.NotificationProperties.ChannelConfig;
import com.lazydevs.notification.core.config.NotificationProperties.ProviderConfig;
import com.lazydevs.notification.core.config.NotificationProperties.TenantConfig;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The default {@link MetaTemplateConnectionResolver} (DD-45): the WhatsApp Business Account of
 * the provider that sends the tenant's WhatsApp messages.
 *
 * <ul>
 *   <li>The tenant's configuration, or with {@code notification.tenant-fallback.enabled=true} the
 *       default tenant's for a tenant without one, as {@code ProviderRegistry} chooses (DD-28).</li>
 *   <li>Its {@code whatsapp} channel's Meta provider: the channel's default provider when it is
 *       Meta, else the first Meta provider (named {@code meta}, or with the bean name
 *       {@value MetaWhatsAppProviderAutoConfiguration#BEAN_NAME} or the class name of
 *       {@link MetaWhatsAppProvider}).</li>
 *   <li>The endpoint and timeout from its properties ({@link MetaSettings}), merged over the
 *       channel's {@code config} as for a send.</li>
 *   <li>The token and the WABA id from the {@link MetaCredentialsProvider} when there is one (its
 *       WABA id, else the {@code waba-id} property), otherwise from the static
 *       {@code access-token} and {@code waba-id} properties.</li>
 * </ul>
 * Empty, so "not connected", when any of these is missing, in particular without a WABA id.
 *
 * @since 1.7.0
 */
public final class PropertiesMetaTemplateConnectionResolver implements MetaTemplateConnectionResolver {

    static final String WHATSAPP = "whatsapp";

    private final NotificationProperties properties;
    private final MetaCredentialsProvider credentials;

    /**
     * @param properties  the library's properties, with the tenants' provider configuration
     * @param credentials the application's credentials provider; {@code null} for the static properties
     */
    public PropertiesMetaTemplateConnectionResolver(NotificationProperties properties,
                                                    MetaCredentialsProvider credentials) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.credentials = credentials;
    }

    @Override
    public Optional<MetaTemplateConnection> resolve(String tenantId) {
        String tenant = tenantId == null || tenantId.isBlank() || "default".equals(tenantId)
                ? properties.getDefaultTenant() : tenantId;
        Optional<Map<String, Object>> merged = providerProperties(properties, tenant);
        if (merged.isEmpty()) {
            return Optional.empty();
        }
        MetaSettings settings = MetaSettings.fromMap(merged.get());
        String wabaProperty = string(merged.get().get(MetaSettings.WABA_ID));
        String token;
        String waba;
        if (credentials != null) {
            MetaCredentials resolved = Objects.requireNonNull(credentials.resolve(tenant),
                    "the MetaCredentialsProvider returned null");
            token = resolved.accessToken();
            waba = resolved.wabaId() != null ? resolved.wabaId() : wabaProperty;
        } else {
            Optional<MetaCredentials> fixed = settings.staticCredentials();
            if (fixed.isEmpty()) {
                return Optional.empty();
            }
            token = fixed.get().accessToken();
            waba = fixed.get().wabaId();
        }
        return waba == null ? Optional.empty() : Optional.of(MetaTemplateConnection.of(settings, token, waba));
    }

    /**
     * The merged channel and Meta provider properties that serve {@code tenant}, empty when it has
     * no enabled WhatsApp channel with a Meta provider.
     */
    static Optional<Map<String, Object>> providerProperties(NotificationProperties properties, String tenant) {
        Map<String, TenantConfig> tenants = properties.getTenants();
        TenantConfig config = tenant == null ? null : tenants.get(tenant);
        if (config == null && properties.getTenantFallback() != null && properties.getTenantFallback().isEnabled()
                && properties.getDefaultTenant() != null) {
            config = tenants.get(properties.getDefaultTenant());
        }
        ChannelConfig channel = config == null || config.getChannels() == null ? null
                : config.getChannels().get(WHATSAPP);
        if (channel == null || !channel.isEnabled() || channel.getProviders() == null) {
            return Optional.empty();
        }
        String defaultName = channel.getDefaultProviderName();
        ProviderConfig provider = defaultName != null && isMeta(defaultName, channel.getProviders().get(defaultName))
                ? channel.getProviders().get(defaultName)
                : channel.getProviders().entrySet().stream()
                .filter(entry -> isMeta(entry.getKey(), entry.getValue()))
                .map(Map.Entry::getValue)
                .findFirst().orElse(null);
        if (provider == null) {
            return Optional.empty();
        }
        Map<String, Object> merged = new LinkedHashMap<>();
        if (channel.getConfig() != null) {
            merged.putAll(channel.getConfig());
        }
        if (provider.getProperties() != null) {
            merged.putAll(provider.getProperties());
        }
        return Optional.of(merged);
    }

    /** Whether a provider entry resolves to {@link MetaWhatsAppProvider}. */
    static boolean isMeta(String name, ProviderConfig provider) {
        if (provider == null) {
            return false;
        }
        if (hasText(provider.getBeanName())) {
            return MetaWhatsAppProviderAutoConfiguration.BEAN_NAME.equals(provider.getBeanName().strip());
        }
        if (hasText(provider.getFqcn())) {
            return MetaWhatsAppProvider.class.getName().equals(provider.getFqcn().strip());
        }
        return MetaWhatsAppProvider.PROVIDER_NAME.equalsIgnoreCase(name);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String string(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString().strip();
        return text.isEmpty() ? null : text;
    }

    @Override
    public String toString() {
        return "PropertiesMetaTemplateConnectionResolver[credentials="
                + (credentials == null ? "properties" : credentials.getClass().getSimpleName()) + "]";
    }
}
