package com.lazydevs.notification.routing.dispatch;

import com.lazydevs.notification.api.Channel;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Retry rules of the dispatcher (DD-43): attempts per channel and the delay
 * before the next attempt.
 *
 * <pre>
 *   backoff(n) = min(initialDelay x multiplier^(n-1), maxDelay) x (1 + uniform(-jitter, +jitter))
 *   delay(n)   = max(backoff(n), min(retryAfter, maxRetryAfter))
 * </pre>
 * where {@code n} is the number of attempts made so far and {@code retryAfter}
 * the provider's or the rate limiter's hint, when there is one.
 *
 * @param maxAttempts        attempts per channel; a channel not listed gets {@code defaultMaxAttempts}
 * @param defaultMaxAttempts attempts of a channel without its own setting, at least 1
 * @param initialDelay       delay after the first failed attempt, positive
 * @param multiplier         growth per attempt, at least 1
 * @param maxDelay           longest computed delay, at least {@code initialDelay}
 * @param jitter             random spread as a fraction of the delay, 0 to 1
 * @param maxRetryAfter      longest {@code Retry-After} hint honoured, positive
 */
public record DispatchPolicy(
        Map<Channel, Integer> maxAttempts,
        int defaultMaxAttempts,
        Duration initialDelay,
        double multiplier,
        Duration maxDelay,
        double jitter,
        Duration maxRetryAfter) {

    /** 5 attempts, 10 s doubling to at most 1 h, 20 % jitter, Retry-After honoured up to 24 h. */
    public static final DispatchPolicy DEFAULTS = new DispatchPolicy(Map.of(), 5, Duration.ofSeconds(10), 2.0,
            Duration.ofHours(1), 0.2, Duration.ofHours(24));

    public DispatchPolicy {
        maxAttempts = maxAttempts == null || maxAttempts.isEmpty() ? Map.of() : new EnumMap<>(maxAttempts);
        maxAttempts.forEach((channel, attempts) -> requireAtLeastOne(attempts, "max-attempts of " + channel));
        requireAtLeastOne(defaultMaxAttempts, "max-attempts");
        requirePositive(initialDelay, "initial-delay");
        requirePositive(maxDelay, "max-delay");
        requirePositive(maxRetryAfter, "max-retry-after");
        if (maxDelay.compareTo(initialDelay) < 0) {
            throw new IllegalArgumentException("notification.routing.dispatch.max-delay (" + maxDelay
                    + ") must not be shorter than initial-delay (" + initialDelay + ")");
        }
        if (!(multiplier >= 1.0)) {
            throw new IllegalArgumentException("notification.routing.dispatch.multiplier must be at least 1, got "
                    + multiplier);
        }
        if (!(jitter >= 0.0 && jitter <= 1.0)) {
            throw new IllegalArgumentException("notification.routing.dispatch.jitter must be between 0 and 1, got "
                    + jitter);
        }
    }

    /** Most attempts a dispatch on {@code channel} gets before it is dead. */
    public int maxAttempts(Channel channel) {
        return maxAttempts.getOrDefault(channel, defaultMaxAttempts);
    }

    /**
     * Delay before the next attempt.
     *
     * @param attemptsMade attempts made so far, at least 1
     * @param retryAfter   the hint of the failed attempt, or {@code null}
     */
    public Duration retryDelay(int attemptsMade, Duration retryAfter) {
        Duration backoff = backoff(attemptsMade);
        if (retryAfter == null || retryAfter.isNegative() || retryAfter.isZero()) {
            return backoff;
        }
        Duration hint = retryAfter.compareTo(maxRetryAfter) > 0 ? maxRetryAfter : retryAfter;
        return hint.compareTo(backoff) > 0 ? hint : backoff;
    }

    /** The jittered exponential backoff after {@code attemptsMade} attempts. */
    Duration backoff(int attemptsMade) {
        int n = Math.max(1, attemptsMade);
        double base = initialDelay.toMillis() * Math.pow(multiplier, (double) n - 1);
        double capped = Math.min(base, maxDelay.toMillis());
        double factor = jitter <= 0.0 ? 1.0
                // Jitter spreads load; it is not a security decision.
                : 1.0 + ThreadLocalRandom.current().nextDouble(-jitter, jitter); // NOSONAR
        return Duration.ofMillis(Math.max(0L, (long) (capped * factor)));
    }

    private static void requireAtLeastOne(Integer value, String name) {
        if (value == null || value < 1) {
            throw new IllegalArgumentException("notification.routing " + name + " must be at least 1, got " + value);
        }
    }

    private static void requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException("notification.routing.dispatch." + name
                    + " must be a positive duration, got " + value);
        }
    }
}
