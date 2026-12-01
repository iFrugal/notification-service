package com.lazydevs.notification.routing.dispatch;

import com.lazydevs.notification.api.routing.DispatchFailure;
import com.lazydevs.notification.api.routing.DispatchFilter;
import com.lazydevs.notification.api.routing.DispatchRecord;
import com.lazydevs.notification.api.routing.DispatchStatus;
import com.lazydevs.notification.api.routing.DispatchStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * {@link DispatchStore} in the application's memory (DD-43), the default when
 * no other store is configured. Decisions do not survive a restart, and every
 * replica has its own: use the JDBC store for durable dispatch.
 *
 * <p>Bounded: beyond {@code maxEntries} records, the oldest terminal records
 * are dropped. Pending records are never dropped.
 */
public class InMemoryDispatchStore implements DispatchStore {

    /** Default bound on the number of records kept. */
    public static final int DEFAULT_MAX_ENTRIES = 10_000;

    private final Map<String, Entry> byId = new LinkedHashMap<>();
    private final Map<String, String> idByKey = new HashMap<>();
    private final int maxEntries;
    private final Clock clock;

    public InMemoryDispatchStore() {
        this(DEFAULT_MAX_ENTRIES, Clock.systemUTC());
    }

    public InMemoryDispatchStore(int maxEntries, Clock clock) {
        if (maxEntries < 1) {
            throw new IllegalArgumentException("maxEntries must be at least 1, got " + maxEntries);
        }
        this.maxEntries = maxEntries;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    private static final class Entry {
        DispatchRecord record;
        String leaseOwner;
        Instant leaseUntil;

        Entry(DispatchRecord record) {
            this.record = record;
        }
    }

    @Override
    public synchronized List<DispatchRecord> recordAll(List<DispatchRecord> records) {
        Instant now = clock.instant();
        List<DispatchRecord> inserted = new ArrayList<>();
        for (DispatchRecord given : records) {
            String key = given.dispatchKey();
            if (idByKey.containsKey(key) || byId.containsKey(given.id())) {
                continue;
            }
            DispatchRecord stored = given.toBuilder()
                    .attempts(0)
                    .nextAttemptAt(given.status() == DispatchStatus.PENDING && given.nextAttemptAt() == null
                            ? now : given.nextAttemptAt())
                    .createdAt(now)
                    .updatedAt(now)
                    .build();
            byId.put(stored.id(), new Entry(stored));
            idByKey.put(key, stored.id());
            inserted.add(given);
        }
        evictBeyondBound();
        return inserted;
    }

    @Override
    public synchronized List<DispatchRecord> claimDue(int limit, Duration lease, String owner) {
        Instant now = clock.instant();
        List<Entry> due = byId.values().stream()
                .filter(e -> e.record.status() == DispatchStatus.PENDING)
                .filter(e -> e.record.nextAttemptAt() == null || !e.record.nextAttemptAt().isAfter(now))
                .filter(e -> e.leaseUntil == null || !e.leaseUntil.isAfter(now))
                .sorted(Comparator.comparing((Entry e) -> e.record.nextAttemptAt(),
                        Comparator.nullsFirst(Comparator.naturalOrder())))
                .limit(limit)
                .toList();
        List<DispatchRecord> claimed = new ArrayList<>(due.size());
        for (Entry e : due) {
            e.leaseOwner = owner;
            e.leaseUntil = now.plus(lease);
            e.record = e.record.toBuilder().attempts(e.record.attempts() + 1).updatedAt(now).build();
            claimed.add(e.record);
        }
        return claimed;
    }

    @Override
    public synchronized boolean renewLease(String id, String owner, Duration lease) {
        Entry e = id == null ? null : byId.get(id);
        if (e == null || e.record.status() != DispatchStatus.PENDING || !Objects.equals(owner, e.leaseOwner)) {
            return false;
        }
        e.leaseUntil = clock.instant().plus(lease);
        return true;
    }

    @Override
    public boolean markSent(String id, String owner, String providerMessageId) {
        return finish(id, owner, r -> r.toBuilder().status(DispatchStatus.SENT)
                .providerMessageId(providerMessageId).nextAttemptAt(null));
    }

    @Override
    public boolean markRetry(String id, String owner, Instant nextAttemptAt, DispatchFailure failure) {
        return finish(id, owner, r -> r.toBuilder().nextAttemptAt(nextAttemptAt)
                .lastFailureType(failure.failureType()).lastError(failure.describe()));
    }

    @Override
    public boolean markDead(String id, String owner, DispatchFailure failure) {
        return finish(id, owner, r -> r.toBuilder().status(DispatchStatus.DEAD).nextAttemptAt(null)
                .lastFailureType(failure.failureType()).lastError(failure.describe()));
    }

    @Override
    public boolean markExpired(String id, String owner) {
        return finish(id, owner, r -> r.toBuilder().status(DispatchStatus.EXPIRED).nextAttemptAt(null));
    }

    @Override
    public boolean markSkipped(String id, String owner, String reason) {
        return finish(id, owner, r -> r.toBuilder().status(DispatchStatus.SKIPPED).skipReason(reason)
                .nextAttemptAt(null));
    }

    private synchronized boolean finish(String id, String owner,
                                        Function<DispatchRecord, DispatchRecord.DispatchRecordBuilder> change) {
        Entry e = byId.get(id);
        if (e == null || e.record.status() != DispatchStatus.PENDING || !Objects.equals(owner, e.leaseOwner)) {
            return false;
        }
        e.record = change.apply(e.record).updatedAt(clock.instant()).build();
        e.leaseOwner = null;
        e.leaseUntil = null;
        return true;
    }

    @Override
    public synchronized Optional<DispatchRecord> find(String id) {
        Entry e = id == null ? null : byId.get(id);
        return e == null ? Optional.empty() : Optional.of(e.record);
    }

    @Override
    public synchronized List<DispatchRecord> list(DispatchFilter filter) {
        List<DispatchRecord> matching = new ArrayList<>();
        for (Entry e : byId.values()) {
            if (filter.matches(e.record)) {
                matching.add(e.record);
            }
        }
        // Insertion order is creation order; newest first.
        Collections.reverse(matching);
        return matching.stream().skip(filter.offset()).limit(filter.limit()).toList();
    }

    @Override
    public synchronized boolean requeue(String id) {
        Entry e = id == null ? null : byId.get(id);
        if (e == null || !e.record.status().requeueable()) {
            return false;
        }
        Instant now = clock.instant();
        e.record = e.record.toBuilder().status(DispatchStatus.PENDING).attempts(0).nextAttemptAt(now)
                .expiresAt(null).updatedAt(now).build();
        e.leaseOwner = null;
        e.leaseUntil = null;
        return true;
    }

    @Override
    public synchronized int purge(Instant olderThan) {
        int purged = 0;
        for (Iterator<Entry> it = byId.values().iterator(); it.hasNext(); ) {
            DispatchRecord r = it.next().record;
            if (r.status().terminal() && r.updatedAt().isBefore(olderThan)) {
                it.remove();
                idByKey.remove(r.dispatchKey());
                purged++;
            }
        }
        return purged;
    }

    /** Number of records held. */
    public synchronized int size() {
        return byId.size();
    }

    private void evictBeyondBound() {
        for (Iterator<Entry> it = byId.values().iterator(); it.hasNext() && byId.size() > maxEntries; ) {
            DispatchRecord r = it.next().record;
            if (r.status().terminal()) {
                it.remove();
                idByKey.remove(r.dispatchKey());
            }
        }
    }
}
