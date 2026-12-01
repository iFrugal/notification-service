package com.lazydevs.notification.api.routing;

/**
 * The decision of a {@link ChannelGate}.
 *
 * @param allowed whether the dispatch may go ahead
 * @param reason  why it may not, {@code null} when allowed
 * @since 1.5.0
 */
public record GateResult(boolean allowed, String reason) {

    private static final GateResult ALLOW = new GateResult(true, null);

    public GateResult {
        if (allowed) {
            reason = null;
        } else {
            RoutingValues.requireText(reason, "deny reason");
        }
    }

    public static GateResult allow() {
        return ALLOW;
    }

    /** @param reason short and stable, it is recorded on the dispatch and used as a metric tag; not blank */
    public static GateResult deny(String reason) {
        return new GateResult(false, reason);
    }
}
