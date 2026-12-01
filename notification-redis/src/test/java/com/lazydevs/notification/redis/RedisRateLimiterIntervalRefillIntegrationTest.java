package com.lazydevs.notification.redis;

import com.lazydevs.notification.api.ratelimit.RateLimiter.Decision;
import com.lazydevs.notification.api.ratelimit.RateLimiter.RateLimitKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * DD-40 against a real Redis: a band with {@code refill: interval} gives its
 * whole window back at once, through the same {@code RateLimitRuleResolver}
 * the in-memory limiter uses.
 */
@SpringBootTest(classes = TestRedisApp.class)
@TestPropertySource(properties = {
        "notification.rate-limit.enabled=true",
        "notification.redis.rate-limit.enabled=true",
        "notification.redis.key-prefix=test-rl39",
        // Email: 2 per 2 seconds, refilled per whole window.
        "notification.rate-limit.by-channel.email.capacity=2",
        "notification.rate-limit.by-channel.email.refill-tokens=2",
        "notification.rate-limit.by-channel.email.refill-period=PT2S",
        "notification.rate-limit.by-channel.email.refill=interval",
        // SMS: an hourly interval band next to a greedy one.
        "notification.rate-limit.by-channel.sms.bandwidths[0].capacity=3",
        "notification.rate-limit.by-channel.sms.bandwidths[0].refill-tokens=3",
        "notification.rate-limit.by-channel.sms.bandwidths[0].refill-period=PT1H",
        "notification.rate-limit.by-channel.sms.bandwidths[0].refill=interval",
        "notification.rate-limit.by-channel.sms.bandwidths[1].capacity=100",
        "notification.rate-limit.by-channel.sms.bandwidths[1].refill-tokens=100",
        "notification.rate-limit.by-channel.sms.bandwidths[1].refill-period=PT1H",
        // Push: the 1.2 greedy band, for contrast.
        "notification.rate-limit.by-channel.push.capacity=3",
        "notification.rate-limit.by-channel.push.refill-tokens=3",
        "notification.rate-limit.by-channel.push.refill-period=PT1H",
})
class RedisRateLimiterIntervalRefillIntegrationTest extends AbstractRedisIntegrationTest {

    @Autowired RedisRateLimiter limiter;
    @Autowired StringRedisTemplate redis;

    @BeforeEach
    void flushRedis() {
        redis.execute((RedisCallback<Void>) c -> {
            c.serverCommands().flushDb();
            return null;
        });
    }

    private int drain(RateLimitKey key) {
        int allowed = 0;
        while (limiter.tryConsume(key).allowed()) {
            allowed++;
        }
        return allowed;
    }

    @Test
    void intervalBand_waitIsTheWholeWindow_greedyBandWaitsForOneToken() {
        RateLimitKey sms = new RateLimitKey("acme", "billing", "sms");
        RateLimitKey push = new RateLimitKey("acme", "billing", "push");

        assertThat(drain(sms)).isEqualTo(3);
        assertThat(drain(push)).isEqualTo(3);
        Decision smsDenied = limiter.tryConsume(sms);
        Decision pushDenied = limiter.tryConsume(push);

        // Interval: nothing comes back before the hour is over.
        assertThat(smsDenied.retryAfter()).isGreaterThan(Duration.ofMinutes(59));
        // Greedy: one token every 20 minutes.
        assertThat(pushDenied.retryAfter()).isBetween(Duration.ofMinutes(19), Duration.ofMinutes(20));
    }

    @Test
    void intervalBand_givesTheWholeWindowBackAtOnce() {
        RateLimitKey email = new RateLimitKey("acme", "billing", "email");
        assertThat(drain(email)).isEqualTo(2);
        assertThat(limiter.tryConsume(email).retryAfter()).isGreaterThan(Duration.ofSeconds(1));

        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100))
                .until(() -> limiter.tryConsume(email).allowed());

        // The token just taken plus the rest of the window: both came back together.
        assertThat(drain(email)).isEqualTo(1);
    }
}
