package com.lazydevs.notification.store.jdbc;

import java.util.ArrayList;
import java.util.List;

/**
 * Answers the newest outbox id that can no longer appear late (DD-42).
 *
 * <p>An outbox id is taken when a row is inserted and becomes visible when
 * its transaction commits, so a low id can become visible after a higher one.
 * Every poll notes, in one statement, the newest committed id, the snapshot's
 * {@code xmin} (no running transaction has a lower transaction id) and then
 * its own transaction id, assigned during that statement and so higher than
 * every transaction id assigned before it.
 *
 * <p>A transaction still holding an id at or below an observation's newest id
 * took that id before the observation, but may have taken its transaction id
 * a moment later (the sequence value comes first inside one {@code INSERT}).
 * So an observation is settled against a <em>witness</em>: a later
 * observation taken at least {@code minDelay} after it, by when every such
 * transaction has a transaction id below the witness's own. Once the current
 * {@code xmin} is above the witness's transaction id, all of them have ended,
 * and every id up to the observation's newest is visible now or never will be
 * (rolled back).
 *
 * <p>In memory on purpose: after a restart the horizon waits for a fresh
 * observation to age. Not thread-safe; one poller owns it.
 */
final class XidHorizon {

    private record Seen(long atMillis, long maxId, long xid) {
    }

    private final long minDelayMillis;
    private List<Seen> observations = new ArrayList<>();
    private long safe;

    XidHorizon(long minDelayMillis) {
        if (minDelayMillis < 0) {
            throw new IllegalArgumentException("minDelayMillis must be at least 0, got " + minDelayMillis);
        }
        this.minDelayMillis = minDelayMillis;
    }

    /**
     * Record one poll's observation at monotonic time {@code nowMillis}.
     *
     * @param maxId newest committed outbox id
     * @param xmin  the poll's snapshot xmin
     * @param xid   the poll's own transaction id, assigned after its snapshot
     * @return every outbox id at or below this is visible now or never will be;
     *         0 until some observation has a witness whose transactions all ended
     */
    long observe(long maxId, long xmin, long xid, long nowMillis) {
        observations.add(new Seen(nowMillis, maxId, xid));
        int lastSettled = -1;
        for (int i = 0; i < observations.size(); i++) {
            Seen seen = observations.get(i);
            Seen witness = null;
            for (int j = i + 1; j < observations.size(); j++) {
                if (observations.get(j).atMillis() - seen.atMillis() >= minDelayMillis) {
                    witness = observations.get(j);
                    break;
                }
            }
            // No witness yet, or a transaction up to the witness's id still runs: this and every later one wait.
            if (witness == null || xmin <= witness.xid()) {
                break;
            }
            safe = Math.max(safe, seen.maxId());
            lastSettled = i;
        }
        if (lastSettled >= 0) {
            observations = new ArrayList<>(observations.subList(lastSettled + 1, observations.size()));
        }
        return safe;
    }

    /** Observations waiting for a witness; bounded by the polls during one long transaction. */
    int pending() {
        return observations.size();
    }

    /**
     * The low watermark after a poll: everything at or below it is settled.
     *
     * @param current           the current watermark
     * @param horizonSafe       {@link #observe}'s answer
     * @param lowestUnprocessed lowest visible consumed id above {@code current} without a
     *                          processed mark, or {@code null} for none
     */
    static long nextWatermark(long current, long horizonSafe, Long lowestUnprocessed) {
        long limit = lowestUnprocessed == null ? horizonSafe : Math.min(horizonSafe, lowestUnprocessed - 1);
        return Math.max(current, limit);
    }
}
