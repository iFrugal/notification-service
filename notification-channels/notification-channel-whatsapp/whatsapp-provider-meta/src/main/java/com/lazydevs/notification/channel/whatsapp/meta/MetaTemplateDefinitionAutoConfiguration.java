package com.lazydevs.notification.channel.whatsapp.meta;

import com.lazydevs.notification.api.template.TemplateStore;
import com.lazydevs.notification.channel.whatsapp.WhatsAppTemplateDefinitionSource;
import com.lazydevs.notification.core.config.NotificationCoreAutoConfiguration;
import com.lazydevs.notification.core.config.NotificationCoreDefaultsAutoConfiguration;
import com.lazydevs.notification.core.config.NotificationProperties;
import com.lazydevs.notification.core.config.NotificationProperties.ChannelConfig;
import com.lazydevs.notification.core.config.NotificationProperties.TenantConfig;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.util.Map;

/**
 * Registers a {@link MetaTemplateDefinitionSource}, so the template admin's WhatsApp preview
 * shows the template Meta approved (DD-45). Opt-in by configuration; all of:
 * <ul>
 *   <li>a template store, which is what the template admin service needs
 *       ({@code notification.template.store.type=memory|jdbc}, or a store bean);</li>
 *   <li>a tenant whose Meta provider properties (or WhatsApp channel config) set {@code waba-id},
 *       or {@code notification.whatsapp.meta.template-definitions.enabled=true};</li>
 *   <li>not {@code notification.whatsapp.meta.template-definitions.enabled=false}.</li>
 * </ul>
 * A {@link WhatsAppTemplateDefinitionSource} bean replaces the source and a
 * {@link MetaTemplateConnectionResolver} bean replaces how each tenant's account and token are
 * found. A {@link MetaHttpTransport} and a {@link MetaCredentialsProvider} bean are used when
 * there is exactly one, as for sends.
 *
 * @since 1.7.0
 */
@AutoConfiguration(after = {NotificationCoreAutoConfiguration.class, NotificationCoreDefaultsAutoConfiguration.class},
        afterName = "com.lazydevs.notification.store.jdbc.JdbcTemplateStoreAutoConfiguration")
@ConditionalOnBean(TemplateStore.class)
@Conditional(MetaTemplateDefinitionAutoConfiguration.OnTemplateDefinitions.class)
@EnableConfigurationProperties({MetaTemplateDefinitionProperties.class, NotificationProperties.class})
public class MetaTemplateDefinitionAutoConfiguration {

    /**
     * The tenants' accounts from their Meta provider properties.
     *
     * @param properties  the library's properties
     * @param credentials the application's {@link MetaCredentialsProvider}, if it has exactly one
     * @return the resolver
     */
    @Bean
    @ConditionalOnMissingBean(MetaTemplateConnectionResolver.class)
    public PropertiesMetaTemplateConnectionResolver metaTemplateConnectionResolver(
            NotificationProperties properties, ObjectProvider<MetaCredentialsProvider> credentials) {
        return new PropertiesMetaTemplateConnectionResolver(properties, credentials.getIfUnique());
    }

    /**
     * The source the WhatsApp template catalog previews with.
     *
     * @param transport   the application's {@link MetaHttpTransport}, if it has exactly one
     * @param connections finds each tenant's account and token
     * @param properties  cache settings
     * @return the source
     */
    @Bean
    @ConditionalOnMissingBean(WhatsAppTemplateDefinitionSource.class)
    public MetaTemplateDefinitionSource metaTemplateDefinitionSource(ObjectProvider<MetaHttpTransport> transport,
                                                                     MetaTemplateConnectionResolver connections,
                                                                     MetaTemplateDefinitionProperties properties) {
        return new MetaTemplateDefinitionSource(transport.getIfUnique(JdkMetaHttpTransport::shared), connections,
                properties.getCacheTtl(), properties.getCacheMaxSize());
    }

    /**
     * {@code enabled} when set, otherwise whether some tenant configures a WABA id for its WhatsApp
     * channel, in the channel's config or a provider's properties.
     */
    static class OnTemplateDefinitions extends SpringBootCondition {

        @Override
        public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
            Binder binder = Binder.get(context.getEnvironment());
            Boolean enabled = binder.bind(MetaTemplateDefinitionProperties.PREFIX + ".enabled", Boolean.class)
                    .orElse(null);
            if (enabled != null) {
                return enabled ? ConditionOutcome.match(MetaTemplateDefinitionProperties.PREFIX + ".enabled=true")
                        : ConditionOutcome.noMatch(MetaTemplateDefinitionProperties.PREFIX + ".enabled=false");
            }
            Map<String, TenantConfig> tenants = binder.bind("notification.tenants",
                    Bindable.mapOf(String.class, TenantConfig.class)).orElse(Map.of());
            for (Map.Entry<String, TenantConfig> tenant : tenants.entrySet()) {
                if (setsWabaId(tenant.getValue())) {
                    return ConditionOutcome.match("tenant " + tenant.getKey() + " sets "
                            + MetaSettings.WABA_ID + " for WhatsApp");
                }
            }
            return ConditionOutcome.noMatch("no tenant sets " + MetaSettings.WABA_ID + " for WhatsApp");
        }

        private static boolean setsWabaId(TenantConfig tenant) {
            ChannelConfig channel = tenant == null || tenant.getChannels() == null ? null
                    : tenant.getChannels().get(PropertiesMetaTemplateConnectionResolver.WHATSAPP);
            if (channel == null) {
                return false;
            }
            if (hasWabaId(channel.getConfig())) {
                return true;
            }
            return channel.getProviders() != null && channel.getProviders().entrySet().stream()
                    .anyMatch(e -> PropertiesMetaTemplateConnectionResolver.isMeta(e.getKey(), e.getValue())
                            && hasWabaId(e.getValue().getProperties()));
        }

        private static boolean hasWabaId(Map<String, Object> properties) {
            Object value = properties == null ? null : properties.get(MetaSettings.WABA_ID);
            return value != null && !value.toString().isBlank();
        }
    }
}
