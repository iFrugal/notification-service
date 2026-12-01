package com.lazydevs.notification.api.routing;

/**
 * What a {@link ChannelGate} decides on behalf of (DD-41).
 *
 * @since 1.5.0
 */
public enum GateKind {

    /** A rule of the operator or the organisation; applies to every rule, mandatory or not. */
    POLICY,

    /** A choice of the recipient; skipped for rules marked {@code mandatory}. */
    PREFERENCE
}
