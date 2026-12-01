package com.lazydevs.notification.api.routing;

import java.util.List;

/**
 * Supplies routing rules (DD-41). The library's default reads them from the
 * {@code notification.routing.rules} configuration; a host can add sources
 * of its own. Rules of all sources are validated together at startup, and an
 * event type may have only one rule.
 *
 * @since 1.5.0
 */
@FunctionalInterface
public interface RoutingRuleSource {

    List<RoutingRule> rules();
}
