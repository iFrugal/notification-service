package com.lazydevs.notification.routing.config;

import com.lazydevs.notification.api.routing.ChannelRule;
import com.lazydevs.notification.api.routing.DispatchFailure;
import com.lazydevs.notification.api.routing.DispatchFilter;
import com.lazydevs.notification.api.routing.DispatchRecord;
import com.lazydevs.notification.api.routing.NotificationEvent;
import com.lazydevs.notification.api.routing.ResolvedRecipient;
import com.lazydevs.notification.api.routing.RoutingRule;
import org.springframework.aot.hint.BindingReflectionHintsRegistrar;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;

/**
 * GraalVM native-image hints for the routing value types a host serialises
 * with Jackson, for example dispatches returned by an admin endpoint or
 * events read from a message. The module itself uses no reflection; the
 * configuration properties are covered by Spring's own AOT processing.
 */
public class RoutingRuntimeHints implements RuntimeHintsRegistrar {

    /** The types registered for JSON binding. */
    static final Class<?>[] BOUND_TYPES = {
            NotificationEvent.class,
            ResolvedRecipient.class,
            RoutingRule.class,
            ChannelRule.class,
            DispatchRecord.class,
            DispatchFailure.class,
            DispatchFilter.class
    };

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        new BindingReflectionHintsRegistrar().registerReflectionHints(hints.reflection(), BOUND_TYPES);
    }
}
