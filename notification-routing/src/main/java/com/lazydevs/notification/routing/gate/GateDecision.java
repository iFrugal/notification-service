package com.lazydevs.notification.routing.gate;

/**
 * The outcome of the gate pipeline for one dispatch.
 *
 * @param allowed whether every gate allowed it
 * @param gateId  the gate that denied it, {@code null} when allowed
 * @param reason  the denying gate's reason, {@code null} when allowed
 */
public record GateDecision(boolean allowed, String gateId, String reason) {

    private static final GateDecision ALLOW = new GateDecision(true, null, null);

    public static GateDecision allow() {
        return ALLOW;
    }

    public static GateDecision deny(String gateId, String reason) {
        return new GateDecision(false, gateId, reason);
    }

    /** {@code gate-id: reason}, as recorded on a skipped dispatch; {@code null} when allowed. */
    public String skipReason() {
        return allowed ? null : gateId + ": " + reason;
    }
}
