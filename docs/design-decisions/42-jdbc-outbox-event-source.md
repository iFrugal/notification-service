# Decision 42: JDBC outbox event source

## Status: DECIDED

## Context

The transactional outbox is the simplest way to emit an event that cannot be lost: the application inserts a row into an outbox table in the same transaction as its business change.
Something then has to read that table.

The obvious reader keeps "the last id I processed" and asks for `id > last`.
That is wrong for a table whose id comes from a sequence.
The id is taken when the row is inserted and the row becomes visible when its transaction commits, so ids commit out of order:

1. Transaction A inserts and gets id 1, and stays open.
2. Transaction B inserts, gets id 2, and commits.
3. The reader sees 2, processes it, and moves its cursor to 2.
4. A commits; row 1 is now visible below the cursor and is never read.

A rolled-back insert leaves a gap that never fills, so "wait until the ids are contiguous" stalls for ever.
A time horizon ("only read rows older than five seconds") trades latency for a guess that a long transaction breaks.

## Decision

> **Requirement on the id.**
> Without a horizon column, every id must be taken by the very `INSERT` that writes its row: a `DEFAULT nextval(...)` (or identity) on a sequence with `CACHE 1`.
> An id taken earlier (an ORM id pool such as Hibernate's `allocationSize` greater than 1, a sequence with `CACHE` greater than 1, a separate `SELECT nextval` before the insert) can be written after the watermark has passed it, and that row is then **never read**.
> When you cannot guarantee this, add an `xid8` column with `DEFAULT pg_current_xact_id()` and set `horizon-column` (see "Horizon column" below).
> At start the source logs a WARN when the id's sequence caches more than one value and no horizon column is set.

`JdbcOutboxEventSource` in `notification-store-jdbc`, enabled with `notification.routing.source.jdbc-outbox.enabled=true`.
The algorithm is ported from a consumer that has run in production; only the names changed.

### Configuration

The outbox table belongs to the host and every name is configurable: `table` (optionally schema-qualified), `columns.id` (a `bigint` from a sequence), `columns.type`, `columns.key` and `columns.tenant` (blank when absent), `columns.payload` (a JSON object), `columns.created-at`.
Names are validated as plain identifiers at startup because they are interpolated into SQL.
`consumer` names this reader; `event-id-prefix` (default: the table name and a colon) makes event ids unique across sources: event id = prefix + row id.
The source only ever runs `SELECT` on the outbox, so a read-only role on it is enough.

### State

Two tables of the library's reference schema:

- `outbox_cursor`: one row per consumer with the low watermark, the lease owner and the lease expiry.
- `outbox_processed`: per consumer and outbox id, `processed_at` (null while the event is failing), `attempts`, `next_attempt_at` and `last_error`.

### One poll

1. **Claim**, in one short transaction:
   - `pg_try_advisory_xact_lock` on the consumer, so claims never interleave; transaction-level, so it is released at commit and works behind a transaction-pooling PgBouncer.
   - One statement notes the newest outbox id, the snapshot's `xmin` and the transaction's own id (`pg_current_xact_id()`), before anything takes a row lock.
   - Lock the cursor row; when another owner's lease is live, this replica is idle for the poll.
     Otherwise take or renew the lease.
   - Read up to `batch-size` rows above the watermark that are neither processed nor waiting out a backoff, oldest first; only rows of the event types the handler routes.
2. **Handle** each event outside any transaction.
   Success inserts a processed mark; failure records the attempt and the next attempt time (`retry-backoff` doubled per attempt, capped at `max-retry-backoff`), and the poll goes on with the next event.
   Each mark renews the lease in the same transaction; a lost lease stops the batch (another replica took over; any event handled twice is harmless because the router is idempotent).
3. **Advance**: the watermark moves to just below the lowest visible routed row without a processed mark, but never past the **horizon**, and marks at or below the new watermark are deleted.

### The horizon

The watermark may pass an id only once that id can no longer appear.
Every claim records an observation: the newest committed id, the snapshot `xmin` (no running transaction has a lower id) and the claim's own transaction id, assigned during that statement and so above every transaction id assigned before it.

A transaction still holding an id at or below an observation's newest id took that id before the observation, but may take its transaction id a moment later (inside one `INSERT`, the sequence value comes first).
An observation is therefore settled against a witness: a later observation at least `watermark-delay` (default 10 s) after it.
By the witness, every such transaction has a transaction id below the witness's own; once the current `xmin` is above the witness's transaction id, all of them have ended, and every id up to the observation's newest id is visible now or never will be.
The snapshot's `xmax` cannot replace the claim's own transaction id: it is the last completed id plus one, and a transaction at or above it appears in neither `xmin` nor the in-progress list.

`newWatermark = max(current, min(horizonSafe, lowestUnprocessed - 1))`.

Reading is not gated by the horizon: a row is read on the first poll after its commit, whatever lower id is still open.
The horizon only decides what the reader may forget.
It lives in memory; after a restart the watermark waits for fresh observations to age.

Consequences of the algorithm:

- Out-of-order commits are delivered exactly once each, barring a handler failure.
- Rolled-back ids and rows of other event types are passed by the horizon; they never hold the watermark.
- A long transaction, or a failing event, holds the watermark back; new events are still read and handled, but the processed set grows until it ends.
  The server's `idle_in_transaction_session_timeout` bounds that.

### Horizon column

The id-based horizon infers "can this id still appear" from the order in which ids and transaction ids are handed out inside one `INSERT`.
That inference fails for ids taken before the insert, so the source offers a direct witness instead: an `xid8` column holding the transaction that wrote the row.

```sql
ALTER TABLE app.outbox ADD COLUMN written_by xid8 NOT NULL DEFAULT pg_current_xact_id();
CREATE INDEX outbox_written_by_idx ON app.outbox (written_by);
```

With `horizon-column: written_by` the low watermark is a transaction id instead of an outbox id:

- rows are read when their `written_by` is at or above the watermark and they are neither processed nor waiting out a backoff, in id order;
- the watermark moves to the lower of the snapshot's `xmin` and the lowest `written_by` of a visible routed row without a processed mark, never backwards;
- processed marks are pruned once their row's `written_by` is below the watermark (or the row is gone).

A row that is not yet visible belongs to a transaction still running, whose id is at or above the snapshot's `xmin` and so at or above the watermark: it is read once it commits, whatever its outbox id and however the id was taken.
No witness delay is needed.
`start-from: latest` starts at the current `xmin`.
The cursor's meaning changes with the setting, so switch an existing consumer by giving it a new `consumer` name.

### Failures

- A row that cannot become an event (payload not a JSON object, blank type) never will: it is logged at ERROR, counted, and marked processed.
- The backoff doubles at most 30 times before the cap applies, so an event failing for a very long time never overflows the computation.
- A failure to write a mark (a database blip) does not stop the batch: the row is read again on a later poll.
- An `Error` thrown by the handler (other than a `VirtualMachineError`) fails that event like an exception; it never cancels the polling.
- A handler failure is retried for ever by default; `max-attempts` gives up after that many attempts, logs at ERROR and marks the row processed.
- `start-from` decides where a consumer without a cursor row starts: `latest` (default; rows already in the table are not routed, so enabling routing on a large outbox does not send old notifications) or `earliest`.

### Single active consumer

The lease keeps one replica reading per consumer; the others poll, see the live lease and stay idle until it runs out or is released on shutdown.
The lease is renewed with every handled event, so it only needs to outlast the slowest single event, not a whole batch.

### Observability

Per consumer: `notification.routing.outbox.lag` (seconds since the oldest unprocessed routed row was written), `notification.routing.outbox.pending` (counted up to 10,000 rows above the watermark), and the counters `notification.routing.outbox.processed`, `.retried` and `.given-up`.

## Why not LISTEN/NOTIFY

It needs a dedicated connection held open for ever, which managed databases and poolers kill (idle-session timeouts, transaction-pooling PgBouncer), and polling is still needed as the safety net for missed notifications.
It would only add code; it could be added later as a wake-up hint, never as the correctness path.

## Why not change data capture

Logical replication slots retain WAL while the consumer is stalled and can fill the disk; Debezium is a separate heavy deployable.
Both are out of proportion for notification volumes.

## Requirements

PostgreSQL 13 or later (`pg_current_xact_id`, `pg_current_snapshot`).

## Consequences

### Positive

- No new infrastructure: the database the application already writes to.
- Survives idle-connection kills and transaction-pooling poolers.
- A read-only role on the outbox is enough.

### Negative

- Latency is the poll interval (default one second).
- The outbox table still needs a retention job of the host's own; the source never deletes from it.
