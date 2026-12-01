package com.lazydevs.notification.routing;

/** Log-injection-safe rendering of event-supplied values. */
public final class LogValues {

    private LogValues() {
    }

    /** {@code value} with control characters and line breaks replaced by {@code _}; {@code "null"} for null. */
    public static String safe(String value) {
        return value == null ? "null" : value.replaceAll("[\\p{Cntrl}]", "_");
    }
}
