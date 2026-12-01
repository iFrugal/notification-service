package com.lazydevs.notification.api.routing;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Durable per-send records of routing decisions and their delivery (DD-43).
 * The library ships an in-memory store and a PostgreSQL one.
 *
 * <p>Claiming: {@link #claimDue} leases due {@link DispatchStatus#PENDING}
 * records to one owner and counts the attempt; a record whose lease has run
 * out can be claimed again. Every {@code mark*} method takes the owner and
 * changes the record only while that owner still holds it, so a dispatcher
 * that lost its lease cannot overwrite the outcome of the one that took over.
 *
 * <p>Times are the store's own (database time for JDBC), never the caller's.
 *
 * @since 1.5.0
 */
public interface DispatchStore {

    /**
     * Record decisions, inserting each one only if no record exists for its
     * {@code (eventId, channel, recipientKey)}; an existing record is never
     * changed. The store stamps {@code createdAt} and {@code updatedAt}, sets
     * {@code nextAttemptAt} of a {@link DispatchStatus#PENDING} record to now
     * when it is {@code null}, and starts {@code attempts} at 0.
     *
     * @return the records that were inserted, as given; a record whose key
     *         already existed is left out
     * @throws RuntimeException when the store could not write; nothing is
     *         guaranteed about which records were written, and recording the
     *         same decisions again is safe
     */
    List<DispatchRecord> recordAll(List<DispatchRecord> records);

    /**
     * Lease up to {@code limit} due {@link DispatchStatus#PENDING} records
     * ({@code nextAttemptAt} reached, no live lease) to {@code owner} for
     * {@code lease}, oldest due first, and count one attempt on each.
     * Concurrent callers never receive the same record.
     *
     * @return the leased records, with their attempt counted
     */
    List<DispatchRecord> claimDue(int limit, Duration lease, String owner);

    /**
     * Extend {@code owner}'s lease on a claimed {@link DispatchStatus#PENDING} record to {@code lease}
     * from now. The dispatcher calls it right before each send, so a record whose lease ran out while
     * earlier records of the batch were sent is not sent once another dispatcher has claimed it.
     *
     * @return {@code false} when {@code owner} no longer holds the record; it must then not be sent
     */
    boolean renewLease(String id, String owner, Duration lease);

    /** Sent. @return {@code false} when {@code owner} no longer holds the record */
    boolean markSent(String id, String owner, String providerMessageId);

    /** Failed, try again at {@code nextAttemptAt}. @return {@code false} when {@code owner} no longer holds the record */
    boolean markRetry(String id, String owner, Instant nextAttemptAt, DispatchFailure failure);

    /** Failed for good. @return {@code false} when {@code owner} no longer holds the record */
    boolean markDead(String id, String owner, DispatchFailure failure);

    /** Not sent because it was too old. @return {@code false} when {@code owner} no longer holds the record */
    boolean markExpired(String id, String owner);

    /**
     * Not sent because there was nowhere to send it (a user without devices).
     *
     * @return {@code false} when {@code owner} no longer holds the record
     */
    boolean markSkipped(String id, String owner, String reason);

    Optional<DispatchRecord> find(String id);

    /** Records matching {@code filter}, newest first. */
    List<DispatchRecord> list(DispatchFilter filter);

    /**
     * Put a {@link DispatchStatus#DEAD} or {@link DispatchStatus#EXPIRED}
     * record back to {@link DispatchStatus#PENDING}, due now, with its
     * attempts reset and its expiry cleared (an operator decided to send it
     * late). Other records are left alone.
     *
     * @return whether the record was requeued
     */
    boolean requeue(String id);

    /**
     * Delete terminal records last updated before {@code olderThan}.
     * {@link DispatchStatus#PENDING} records are never purged.
     *
     * @return how many records were deleted
     */
    int purge(Instant olderThan);
}
