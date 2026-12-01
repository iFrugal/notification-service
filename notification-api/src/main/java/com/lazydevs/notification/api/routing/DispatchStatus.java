package com.lazydevs.notification.api.routing;

import com.fasterxml.jackson.annotation.JsonEnumDefaultValue;

/**
 * State of one dispatch: one event, one channel, one recipient (DD-43).
 *
 * @since 1.5.0
 */
public enum DispatchStatus {

    /** Allowed by every gate and waiting to be sent, or between retries. */
    PENDING,

    /** Accepted by the provider. Terminal. */
    SENT,

    /** Failed for good: a permanent or ambiguous failure, or out of attempts. Terminal until requeued. */
    DEAD,

    /** Not sent by decision: a gate denied it, or the provider had nowhere to send it. Terminal. */
    SKIPPED,

    /** Recorded by a rule in shadow mode, never sent. Terminal. */
    SHADOW,

    /** Not sent because the rule's {@code maxAge} had passed. Terminal until requeued. */
    EXPIRED,

    /** A status written by a newer library version. */
    @JsonEnumDefaultValue
    UNKNOWN;

    /** Whether nothing more happens to the dispatch unless an operator requeues it. */
    public boolean terminal() {
        return this != PENDING;
    }

    /** Whether an operator may put the dispatch back to {@link #PENDING}. */
    public boolean requeueable() {
        return this == DEAD || this == EXPIRED;
    }
}
