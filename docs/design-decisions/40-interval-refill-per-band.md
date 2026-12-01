# Decision 40: Interval refill per rate-limit band

## Status: DECIDED

## Context

Every rate-limit band (DD-12, DD-30) refilled greedily: with `capacity: 10`, `refill-tokens: 10`, `refill-period: 1m`, one token came back every 6 seconds.
That models "at most 10 per minute on average", not "10 per minute window".
Many provider quotas are windows: the provider counts sends per minute (or per day) and resets the count when the window ends.
A greedy band then lets through more sends in a provider window than the provider accepts: after a burst of 10, a token returns 6 seconds later and the 11th send of the provider's minute is rejected by the provider instead of being held by the limiter.

Bucket4j supports both: `refillGreedy(tokens, period)` and `refillIntervally(tokens, period)`, which adds all tokens at once when a whole period has passed.

## Decision

`refill` on each band, an enum `RateLimitRefill { GREEDY, INTERVAL }`, bound case-insensitively (`greedy` / `interval`):

```yaml
notification:
  rate-limit:
    enabled: true
    by-channel:
      sms:
        bandwidths:
          - capacity: 10
            refill-tokens: 10
            refill-period: 1m
            refill: interval        # the whole window comes back at the end of each minute
          - capacity: 1000
            refill-tokens: 1000
            refill-period: 1d       # greedy, the default
      email:
        capacity: 100               # the single-band form takes it too
        refill-tokens: 100
        refill-period: 1h
        refill: interval
```

- `RateLimitBandwidth.refill` and `RateLimitRule.refill`, default `GREEDY`, so every existing rule keeps its behaviour.
- On a rule, `refill` is a single-band field like `capacity`, `refill-tokens` and `refill-period`: setting it together with `bandwidths` fails startup with the existing "use one or the other" message, which now names `refill` too.
  Each band then carries its own `refill`.
- `RateLimitRuleResolver.bucketConfiguration` maps `INTERVAL` to `refillIntervally` and `GREEDY` to `refillGreedy`.
  It is the only place both limiters build a configuration, so the in-memory `Bucket4jRateLimiter` and the `RedisRateLimiter` behave the same.
- `RateLimitBandwidth` keeps its 1.2.1 three-argument constructor (greedy) and gains a four-argument one; the Lombok all-arguments constructor is replaced by these two so the arity of the public constructor does not change.

Semantics, as Bucket4j defines them:

- A bucket starts full.
- An interval band adds `refill-tokens` (capped at `capacity`) each time a whole `refill-period` has passed since the bucket was created.
  Windows are relative to the bucket's creation, not aligned to wall-clock minutes; the provider's window and ours can be offset, so leave headroom when the provider is strict.
- A denied request's `Retry-After` is the time to the end of the current window for an interval band, not a fraction of the period.

### Existing Redis buckets

Bucket4j stores the configuration in the bucket's Redis value when the bucket is created; later calls use the stored configuration, not the one in the application.
That has been true for every rule change since DD-14 and holds for `refill` too: switching a band to `interval` affects buckets created afterwards.

The bucket key is written with `ExpirationAfterWriteStrategy.basedOnTimeForRefillingBucketUpToMax(1h)`: its time to live is reset on every request to "until the bucket would be full again, plus one hour".
An idle bucket therefore disappears about an hour after it refilled and is recreated with the new configuration; a bucket that keeps receiving traffic keeps the old one.

We do not replace configurations automatically:

- Bucket4j's `withImplicitConfigurationReplacement(version, strategy)` needs a configuration version that only grows.
  A version derived from the rule's content is not monotonic (changing a rule back gives a lower or equal number), so it would need an operator-maintained counter: a new property whose only job is to be remembered.
- Putting a hash of the rule in the key would reset every bucket to full on the upgrade and on every rule edit, which is the opposite of what a limiter should do during a deploy.

To apply a changed rule at once, delete the bucket keys (`<prefix>:ratelimit:*` and `<prefix>:ratelimit-shared:*`, with `SCAN` and `UNLINK`); the next request recreates them full with the new configuration.
The in-memory limiter reads its rules at startup, so a restart applies them.

## Consequences

### Positive

- Provider window quotas can be modelled exactly, per band, next to greedy bands.
- One mapping for both limiters.

### Negative

- Windows are not aligned to the wall clock.
- A changed rule reaches busy Redis buckets only after their keys are deleted.

## Testing

- `Bucket4jRateLimiterIntervalRefillTest`: with a manual clock, nothing comes back before the whole period and the whole window comes back at once; greedy for contrast; an interval band next to a greedy band; the mapping to Bucket4j.
- `RateLimitRuleBindingTest`: binding per band and on the single-band rule, default greedy, `refill` together with `bandwidths` refused.
- `RedisRateLimiterIntervalRefillIntegrationTest` (Testcontainers): the wait of an interval band is the whole window where a greedy band waits for one token, and a 2-second window comes back whole.

## Related Decisions

- [12-rate-limiting.md](./12-rate-limiting.md) - the limiter
- [14-distributed-redis-backends.md](./14-distributed-redis-backends.md) - the Redis limiter
- [23-per-channel-overrides.md](./23-per-channel-overrides.md) - rule precedence
- [30-rate-limit-bandwidths-scope-refund.md](./30-rate-limit-bandwidths-scope-refund.md) - bands, scope and refunds
