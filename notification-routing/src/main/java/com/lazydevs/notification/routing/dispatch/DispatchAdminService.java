package com.lazydevs.notification.routing.dispatch;

import com.lazydevs.notification.api.routing.DispatchFilter;
import com.lazydevs.notification.api.routing.DispatchRecord;
import com.lazydevs.notification.api.routing.DispatchStore;
import com.lazydevs.notification.routing.LogValues;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Operator view of the dispatches (DD-43): list, find, and requeue a dead or
 * expired dispatch. Framework-free, so a host can expose it through whatever
 * admin surface it has; every requeue is logged with its actor.
 */
@Slf4j
public class DispatchAdminService {

    private final DispatchStore store;

    public DispatchAdminService(DispatchStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    /** Dispatches matching {@code filter}, newest first. */
    public List<DispatchRecord> list(DispatchFilter filter) {
        return store.list(filter == null ? DispatchFilter.all() : filter);
    }

    public Optional<DispatchRecord> find(String id) {
        return store.find(id);
    }

    /**
     * Put a {@code DEAD} or {@code EXPIRED} dispatch back to {@code PENDING},
     * due now, attempts reset, expiry cleared. For an {@code AMBIGUOUS} failure,
     * check with the provider first that the message was not delivered.
     *
     * @param actor who asked, for the log; may be {@code null}
     * @return whether the dispatch was requeued; {@code false} when it does not
     *         exist or is in another state
     */
    public boolean requeue(String id, String actor) {
        boolean requeued = store.requeue(id);
        log.info("Dispatch requeue: dispatchId={}, actor={}, requeued={}", LogValues.safe(id),
                LogValues.safe(actor), requeued);
        return requeued;
    }
}
