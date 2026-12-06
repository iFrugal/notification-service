package com.lazydevs.notification.channel.whatsapp.meta;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * {@code notification.whatsapp.meta.template-definitions.*}: reading approved templates from
 * Meta for the template admin's WhatsApp preview (DD-45).
 *
 * <pre>
 * notification:
 *   whatsapp:
 *     meta:
 *       template-definitions:
 *         # enabled: true        # default: on when a tenant's Meta provider sets waba-id
 *         cache-ttl: 10m
 *         cache-max-size: 1000
 * </pre>
 *
 * @since 1.7.0
 */
@Data
@ConfigurationProperties(prefix = MetaTemplateDefinitionProperties.PREFIX)
public class MetaTemplateDefinitionProperties {

    /** Property prefix. */
    public static final String PREFIX = "notification.whatsapp.meta.template-definitions";

    /**
     * Whether to read template definitions from Meta. Unset: on when some tenant's Meta provider
     * properties (or its WhatsApp channel config) set {@code waba-id}; {@code true} also without
     * one, for a {@code MetaCredentialsProvider} that supplies the WABA id; {@code false}: off.
     */
    private Boolean enabled;

    /** How long a definition is cached before Meta is asked again. */
    private Duration cacheTtl = MetaTemplateDefinitionSource.DEFAULT_CACHE_TTL;

    /** Most definitions cached. */
    private long cacheMaxSize = MetaTemplateDefinitionSource.DEFAULT_CACHE_MAX_SIZE;
}
