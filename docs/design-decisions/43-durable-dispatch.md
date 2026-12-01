# Decision 43: Durable dispatch

## Status: DECIDED

## Context

The router (DD-41) turns an event into decisions, one per channel and recipient.
Sending them inside the router would tie every channel to the slowest one: a rate-limited WhatsApp send would hold the event, and a retry would re-resolve every recipient.
The existing synchronous retry (DD-13) holds the caller's thread and gives up after a few seconds into a dead-letter buffer.

## Decision

Every decision is a durable row, a `DispatchRecord`, and a dispatcher drains the pending ones through the existing `NotificationService.send` path.

### The record

One per `(eventId, channel, recipientKey)`, unique:
`id`, `tenantId`, `eventId`, `eventType`, `channel`, `recipientKey`, `recipient` (stored as JSON), `templateId`, `model` (stored as JSON), `locale`, `status`, `skipReason`, `attempts`, `nextAttemptAt`, `lastFailureType`, `lastError` (redacted, at most 2000 characters), `providerMessageId`, `occurredAt`, `expiresAt` (`occurredAt + maxAge`, or none), `createdAt`, `updatedAt`.

Statuses (`DispatchStatus`):

| Status | Meaning | Terminal |
|--------|---------|----------|
| `PENDING` | Allowed and live; waiting to be sent, or between retries | no |
| `SENT` | Accepted by the provider | yes |
| `DEAD` | Permanent or ambiguous failure, or out of attempts | until requeued |
| `SKIPPED` | Denied by a gate, or nowhere to send at send time (a push user without devices) | yes |
| `SHADOW` | Recorded by a rule in shadow mode, never sent | yes |
| `EXPIRED` | Not sent because `maxAge` had passed | until requeued |

`UNKNOWN` is reserved for a status written by a newer version.

### The store SPI

`DispatchStore` in `notification-api`:

- `recordAll(records)`: insert-if-absent per key, never overwrite; returns the records inserted.
- `renewLease(id, owner, lease)`: extend the owner's lease right before a send; `false` when another owner holds it.
- `claimDue(limit, lease, owner)`: lease due `PENDING` records to `owner` and count one attempt on each; concurrent callers never get the same record, and a record whose lease ran out is claimable again.
- `markSent`, `markRetry(nextAttemptAt, failure)`, `markDead(failure)`, `markExpired`, `markSkipped(reason)`: each takes the owner and changes the record only while that owner holds it, so a dispatcher whose lease ran out cannot overwrite the outcome of the one that took over.
- `find(id)`, `list(filter)` (status, tenant, event type, event id, offset and limit, newest first), `requeue(id)`, `purge(olderThan)`.

`InMemoryDispatchStore` (notification-routing) is the default: bounded (`notification.routing.dispatch.max-entries`, oldest finished records dropped first), per JVM, lost on restart.
`JdbcDispatchStore` (notification-store-jdbc) replaces it with `notification.store.type=jdbc`:

- `INSERT ... ON CONFLICT DO NOTHING`, no upsert, so row-level security is never evaluated against another tenant's row (the lesson of the 1.4.0 provider-message fix);
- claims with `UPDATE ... WHERE id IN (SELECT ... FOR UPDATE SKIP LOCKED) RETURNING`;
- finished rows purged `notification.routing.dispatch.retention` (default 30 days) after their last change, by the existing `JdbcStorePurger`;
- database time everywhere except a retry's `next_attempt_at`, which the dispatcher computes.

### The dispatcher

A module-owned single thread polls every `interval` (default 1 s), claims up to `batch-size` (default 50) under a `lease` (default 5 min) as `owner` (default host name plus a random suffix), and sends them one by one; a full batch is followed at once by the next.
Right before each send the record's lease is renewed with `renewLease`, fenced on the owner; a record another dispatcher claimed meanwhile (because earlier sends of the batch outlasted the lease) is skipped as `lease_lost` and not sent here.
An `Error` from a send (other than a `VirtualMachineError`) is retried like an unexpected exception, and never stops the polling thread.

Per dispatch:

1. `expiresAt` reached: `EXPIRED`, not sent.
2. Otherwise build a `NotificationRequest`: channel, template, recipient, model as template data, tenant, `notificationType` = event type, `correlationId` = event id, `callerId` = `notification.routing.dispatch.caller-id`, metadata `eventId`, `dispatchId` and `locale`, and the idempotency key `eventId:channel:recipientKey` (its SHA-256 as `sha256:<hex>` when longer than 255 characters).
   The tenant is bound as `TenantContext` around the send.
3. Map the outcome:

| Outcome of `send` | Dispatch |
|-------------------|----------|
| `SENT`, `DELIVERED`, `ACCEPTED`, `PROCESSING` | `SENT` with the provider message id |
| `FAILED` with `TRANSIENT` or `UNKNOWN` (or none) | retry |
| `RateLimitExceededException` | retry, after the limiter's `Retry-After` at least |
| `IdempotencyInProgressException` on the first attempt (the same key is being sent elsewhere) | retry |
| `IdempotencyInProgressException` on a later attempt (the key of an earlier attempt is still held) | `DEAD`, `IDEMPOTENCY_POLICY_BLOCKS_RETRY`, the last attempt's failure type or `AMBIGUOUS` |
| a replayed `FAILED` (the store answered with an earlier attempt's failure) | `DEAD`, `IDEMPOTENCY_POLICY_BLOCKS_RETRY`, the replayed failure type |
| any other unexpected exception | retry, as `UNKNOWN` |
| `FAILED` with `PERMANENT`, `REJECTED` without a type | `DEAD` |
| `NotificationException` (template, configuration, provider resolution, key reuse) | `DEAD`, `PERMANENT` |
| `FAILED` with `AMBIGUOUS` | `DEAD`, `AMBIGUOUS`, never retried blindly |
| `FAILED` with error code `NO_DEVICES` | `SKIPPED`, `no-devices: NO_DEVICES` |

A retry waits `min(initial-delay x multiplier^(n-1), max-delay)` with `jitter`, raised to the response's `retryAfter` when that is longer, the hint capped at `max-retry-after` (defaults: 10 s, 2, 1 h, 0.2, 24 h).
When the attempt just made was the channel's last (`notification.routing.channels.<channel>.max-attempts`, default 5) the dispatch is `DEAD` instead, keeping the last failure's type.

No API change was needed: `NotificationResponse` already carries `failureType` and `retryAfter` (DD-31), and the dispatcher reads them.

### Why `UNKNOWN` is retried

It is the default `RetryPredicate`'s stance (DD-13): an unclassified failure is more often a transient fault than a bad request, and the attempt limit bounds the cost.

### Why `AMBIGUOUS` is dead

The provider may have accepted the message (a read timeout after the request was written).
Retrying would risk a duplicate the recipient sees; leaving it `DEAD` lets an operator check the provider and decide.
`DispatchAdminService.requeue` is that decision.

### Why a user without devices is skipped, not dead

The send path classifies `NO_DEVICES` as `PERMANENT` because a retry cannot help.
For routing it is an expected outcome, not a fault, so it does not belong with the dead rows an operator is alerted on.

### Requeue

`requeue(id)` puts a `DEAD` or `EXPIRED` record back to `PENDING`, due now, with attempts reset and `expiresAt` cleared (an operator decided to send it late).
Other statuses are left alone.
`DispatchAdminService` (list, find, requeue with an actor for the log) is framework-free so a host exposes it through its own admin surface; there is no REST controller in this version.

### Several replicas

Claims never overlap (`SKIP LOCKED`), and outcomes are fenced by the lease owner.
If a lease runs out in the middle of a send, another replica may claim and send the same dispatch; the shared idempotency key stops the second send when an idempotency store shared by the replicas is configured (`notification.store.type=jdbc` or `redis`).
Because the lease is renewed before each send, `lease` must outlast one send (including the send path's own retries), not a whole batch.

Routing and dispatch can run in different replicas: `notification.routing.dispatch.enabled=false` keeps a replica routing only.

### Interplay with the send path

The dispatcher calls the existing send path unchanged, so everything configured there applies: templates, the recipient guard, rate limits, in-process retries, audit, the dead-letter store, metrics.
Two consequences:

- With `notification.retry.enabled=true`, each dispatch attempt can itself be several provider attempts; size `lease` accordingly.
- With `notification.dead-letter.enabled=true`, a failed routed send is also recorded in the dead-letter store.
  The dispatch table is the record of routed sends; the dead-letter store can stay off in a routing-only service.
- **Routed sends need `notification.idempotency.failure-policy=RELEASE_ALL` (the default).**
  A retry sends under the same key, so it can only resend when the failed attempt released the key.
  With `KEEP` the key stays held and the retry gets `IdempotencyInProgressException`; with `RELEASE_TRANSIENT` an `UNKNOWN` (or other non-transient) failure is replayed from the store.
  Rather than burning its attempts without a send, the dispatch is made `DEAD` at once with error code `IDEMPOTENCY_POLICY_BLOCKS_RETRY`, and the dispatcher logs a WARN at startup when the policy is not `RELEASE_ALL` or idempotency is off.
  Requeue such a dispatch once its key is released or has expired.

### Observability

`notification.dispatch{channel,outcome}`: `sent`, `retry`, `dead`, `expired`, `skipped`, `lease_lost`.
Log lines and the MDC carry `eventId`, `dispatchId`, `tenantId` and `channel`; a dead dispatch is logged at WARN.

### Ordering

Not guaranteed and not relied on.
`maxAge` covers "late is worse than never".

## Consequences

### Positive

- A provider outage delays notifications instead of losing them.
- One slow or rate-limited channel does not hold the others.
- Every decision and outcome is queryable: "why did this person not get the email" has an answer.

### Negative

- One more table and a polling thread.
- The dispatch table holds recipients and models (personal data) until purged; size `retention` to the support window.
