package com.lazydevs.notification.api.routing;

/**
 * Criteria for listing dispatches, newest first (DD-43). {@code null}
 * criteria match everything.
 *
 * @param status    only this status
 * @param tenantId  only this tenant
 * @param eventType only this event type
 * @param eventId   only this event
 * @param offset    records to skip, at least 0
 * @param limit     most records returned, 1 to {@link #MAX_LIMIT}
 * @since 1.5.0
 */
public record DispatchFilter(
        DispatchStatus status,
        String tenantId,
        String eventType,
        String eventId,
        int offset,
        int limit) {

    /** Default page size. */
    public static final int DEFAULT_LIMIT = 50;

    /** Largest page size. */
    public static final int MAX_LIMIT = 500;

    public DispatchFilter {
        if (offset < 0) {
            throw new IllegalArgumentException("offset must be at least 0, got " + offset);
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT + ", got " + limit);
        }
        tenantId = RoutingValues.hasText(tenantId) ? tenantId : null;
        eventType = RoutingValues.hasText(eventType) ? eventType : null;
        eventId = RoutingValues.hasText(eventId) ? eventId : null;
    }

    /** Every dispatch, first page. */
    public static DispatchFilter all() {
        return new DispatchFilter(null, null, null, null, 0, DEFAULT_LIMIT);
    }

    /** First page of one status. */
    public static DispatchFilter ofStatus(DispatchStatus status) {
        return new DispatchFilter(status, null, null, null, 0, DEFAULT_LIMIT);
    }

    /** Whether {@code record} matches the criteria (paging aside). */
    public boolean matches(DispatchRecord record) {
        return (status == null || status == record.status())
                && (tenantId == null || tenantId.equals(record.tenantId()))
                && (eventType == null || eventType.equals(record.eventType()))
                && (eventId == null || eventId.equals(record.eventId()));
    }
}
