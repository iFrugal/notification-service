package com.lazydevs.notification.api.routing;

/**
 * Whether a routing rule sends (DD-41).
 *
 * @since 1.5.0
 */
public enum RoutingMode {

    /** Decisions are recorded and allowed dispatches are sent. */
    LIVE,

    /** Decisions are recorded, nothing is sent: to compare with an existing sender before switching over. */
    SHADOW
}
