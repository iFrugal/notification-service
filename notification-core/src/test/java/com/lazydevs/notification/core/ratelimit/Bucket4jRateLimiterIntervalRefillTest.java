package com.lazydevs.notification.core.ratelimit;

import com.lazydevs.notification.api.ratelimit.RateLimiter.Decision;
import com.lazydevs.notification.api.ratelimit.RateLimiter.RateLimitKey;
import com.lazydevs.notification.core.config.NotificationProperties;
import com.lazydevs.notification.core.config.NotificationProperties.RateLimitBandwidth;
import com.lazydevs.notification.core.config.NotificationProperties.RateLimitRefill;
import com.lazydevs.notification.core.config.NotificationProperties.RateLimitRule;
import com.lazydevs.notification.core.ratelimit.Bucket4jRateLimiterBandsScopeRefundTest.ManualTimeMeter;
import io.github.bucket4j.Bandwidth;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DD-40: {@code refill: interval} gives a band's tokens back all at once per
 * whole period, where {@code greedy} spreads them over the period.
 */
class Bucket4jRateLimiterIntervalRefillTest {

    private static final RateLimitKey KEY = new RateLimitKey("acme", "billing", "sms");

    private final ManualTimeMeter clock = new ManualTimeMeter();

    private Bucket4jRateLimiter limiter(RateLimitRule rule) {
        NotificationProperties properties = new NotificationProperties();
        properties.getRateLimit().setEnabled(true);
        properties.getRateLimit().setDefaultRule(rule);
        return new Bucket4jRateLimiter(properties, clock);
    }

    private static RateLimitRule singleBand(RateLimitRefill refill) {
        RateLimitRule rule = new RateLimitRule(10, 10, Duration.ofMinutes(1));
        rule.setRefill(refill);
        return rule;
    }

    private static int drain(Bucket4jRateLimiter limiter) {
        int allowed = 0;
        while (limiter.tryConsume(KEY).allowed()) {
            allowed++;
        }
        return allowed;
    }

    @Test
    void interval_noTokenBeforeTheWholePeriod_thenTheWholeWindowAtOnce() {
        Bucket4jRateLimiter limiter = limiter(singleBand(RateLimitRefill.INTERVAL));
        assertThat(drain(limiter)).isEqualTo(10);

        Decision denied = limiter.tryConsume(KEY);
        assertThat(denied.allowed()).isFalse();
        // The wait is to the end of the period, not one tenth of it.
        assertThat(denied.retryAfter()).isEqualTo(Duration.ofMinutes(1));

        clock.advance(Duration.ofSeconds(59));
        assertThat(limiter.tryConsume(KEY).allowed()).isFalse();

        clock.advance(Duration.ofSeconds(1));
        assertThat(drain(limiter)).isEqualTo(10);
    }

    @Test
    void greedy_default_givesTokensBackSpreadOverThePeriod() {
        Bucket4jRateLimiter limiter = limiter(new RateLimitRule(10, 10, Duration.ofMinutes(1)));
        assertThat(drain(limiter)).isEqualTo(10);

        Decision denied = limiter.tryConsume(KEY);
        assertThat(denied.retryAfter()).isEqualTo(Duration.ofSeconds(6));

        clock.advance(Duration.ofSeconds(30));
        assertThat(drain(limiter)).isEqualTo(5);
    }

    @Test
    void mixedBands_intervalBandAndGreedyBandEachKeepTheirOwnRefill() {
        RateLimitRule rule = new RateLimitRule();
        rule.setBandwidths(List.of(
                new RateLimitBandwidth(2, 2, Duration.ofMinutes(1), RateLimitRefill.INTERVAL),
                new RateLimitBandwidth(5, 5, Duration.ofHours(1))));
        Bucket4jRateLimiter limiter = limiter(rule);

        assertThat(drain(limiter)).isEqualTo(2);
        clock.advance(Duration.ofSeconds(30));
        // A greedy minute band would have one token by now; the interval band has none.
        assertThat(limiter.tryConsume(KEY).allowed()).isFalse();
        clock.advance(Duration.ofSeconds(30));
        assertThat(drain(limiter)).isEqualTo(2);
        clock.advance(Duration.ofMinutes(1));
        // The hour band (greedy, 5 per hour) has 1 token plus about 0.17 refilled.
        assertThat(drain(limiter)).isEqualTo(1);
    }

    @Test
    void bucketConfiguration_mapsRefillToBucket4j() {
        RateLimitRule rule = new RateLimitRule();
        rule.setBandwidths(List.of(
                new RateLimitBandwidth(2, 2, Duration.ofMinutes(1), RateLimitRefill.INTERVAL),
                new RateLimitBandwidth(5, 5, Duration.ofHours(1), null)));

        Bandwidth[] bands = RateLimitRuleResolver.bucketConfiguration(rule).getBandwidths();

        assertThat(bands[0].isRefillIntervally()).isTrue();
        assertThat(bands[0].getRefillPeriodNanos()).isEqualTo(Duration.ofMinutes(1).toNanos());
        assertThat(bands[1].isRefillIntervally()).isFalse();
    }
}
