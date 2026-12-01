package com.lazydevs.notification.api.routing;

/**
 * Decides whether one event may go to one recipient on one channel (DD-41).
 * Hosts implement gates for their own policies (an organisation switching a
 * notification off) and preferences (a user opting out of a channel).
 *
 * <p>A gate runs for every dispatch when {@link #global()} is {@code true},
 * otherwise only where a channel rule names its {@link #id()} under
 * {@code gates}. Gates of kind {@link GateKind#PREFERENCE} do not run for
 * rules marked {@code mandatory}. The first deny wins and is recorded.
 *
 * <p>A gate that throws fails the whole event, which its source then retries.
 *
 * @since 1.5.0
 */
public interface ChannelGate {

    /** Unique id, named by channel rules and recorded with a deny. Not blank. */
    String id();

    /** Whether the gate is a policy or a preference. */
    GateKind kind();

    /** Evaluate the gate for one dispatch. */
    GateResult evaluate(GateContext context);

    /**
     * Whether the gate runs for every dispatch, after the built-in
     * configuration gates and before the rule's named gates. Global gates run
     * in Spring {@code @Order}.
     */
    default boolean global() {
        return false;
    }
}
