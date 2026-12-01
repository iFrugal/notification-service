package com.lazydevs.notification.routing.config;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.routing.ChannelRule;
import com.lazydevs.notification.api.routing.RoutingRule;
import com.lazydevs.notification.api.routing.RoutingRuleSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The default {@link RoutingRuleSource}: {@code notification.routing.rules}
 * from the application's configuration, so rules can live in
 * {@code application.yml} or in a file it imports
 * ({@code spring.config.import: classpath:routing-rules.yml}).
 */
public class PropertiesRoutingRuleSource implements RoutingRuleSource {

    private final List<RoutingRule> rules;

    public PropertiesRoutingRuleSource(RoutingProperties properties) {
        Objects.requireNonNull(properties, "properties");
        List<RoutingRule> converted = new ArrayList<>();
        for (RoutingProperties.Rule rule : properties.getRules()) {
            converted.add(rule == null ? null : toRule(rule));
        }
        this.rules = java.util.Collections.unmodifiableList(converted);
    }

    private static RoutingRule toRule(RoutingProperties.Rule rule) {
        Map<Channel, ChannelRule> channels = new LinkedHashMap<>();
        if (rule.getChannels() != null) {
            rule.getChannels().forEach((channel, settings) -> channels.put(channel, settings == null ? null
                    : new ChannelRule(trim(settings.getTemplateId()), settings.getGates(), settings.getAttributes())));
        }
        return new RoutingRule(trim(rule.getEventType()), rule.getMode(), rule.isMandatory(), rule.getMaxAge(),
                rule.getAttributes(), channels);
    }

    private static String trim(String value) {
        return value == null ? null : value.trim();
    }

    @Override
    public List<RoutingRule> rules() {
        return rules;
    }
}
