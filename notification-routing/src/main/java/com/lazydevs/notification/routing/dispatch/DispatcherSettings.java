package com.lazydevs.notification.routing.dispatch;

import java.time.Duration;
import java.util.Objects;

/**
 * How the dispatcher polls (DD-43).
 *
 * @param interval  delay between polls when the last one found less than a full batch
 * @param batchSize most dispatches claimed per poll, at least 1
 * @param lease     how long a claimed dispatch stays with this dispatcher. The
 *                  lease of each record is renewed right before its send, so it
 *                  must outlast one send (with the send path's own retries), not
 *                  a whole batch; a send longer than the lease can still be
 *                  repeated by another replica, which only a shared idempotency
 *                  store then stops
 * @param owner     this dispatcher's name on its leases, unique per replica
 * @param callerId  caller id of the sends, part of their idempotency scope
 */
public record DispatcherSettings(Duration interval, int batchSize, Duration lease, String owner, String callerId) {

    public DispatcherSettings {
        positive(interval, "interval");
        positive(lease, "lease");
        if (batchSize < 1) {
            throw new IllegalArgumentException("notification.routing.dispatch.batch-size must be at least 1, got "
                    + batchSize);
        }
        if (owner == null || owner.isBlank()) {
            throw new IllegalArgumentException("notification.routing.dispatch.owner must not be blank");
        }
    }

    private static void positive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException("notification.routing.dispatch." + name
                    + " must be a positive duration, got " + value);
        }
    }
}
