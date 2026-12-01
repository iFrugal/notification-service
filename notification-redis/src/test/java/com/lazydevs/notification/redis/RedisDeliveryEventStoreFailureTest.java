package com.lazydevs.notification.redis;

import com.lazydevs.notification.api.delivery.DeliveryEvent;
import com.lazydevs.notification.api.delivery.DeliveryEventStoreException;
import com.lazydevs.notification.api.delivery.DeliveryStatus;
import com.lazydevs.notification.core.config.NotificationProperties;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * DD-39: {@link RedisDeliveryEventStore#addOrThrow} reports a Redis failure,
 * {@link RedisDeliveryEventStore#add} keeps swallowing it.
 */
class RedisDeliveryEventStoreFailureTest {

    @Test
    @SuppressWarnings("unchecked")
    void redisDown_addOrThrowThrows_addSwallows() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ListOperations<String, String> list = mock(ListOperations.class);
        when(redis.opsForList()).thenReturn(list);
        when(list.leftPush(anyString(), anyString())).thenThrow(new RedisConnectionFailureException("down"));
        RedisDeliveryEventStore store = new RedisDeliveryEventStore(redis, new NotificationProperties());
        DeliveryEvent event = new DeliveryEvent(Instant.now(), "ses", "m-1", "e-1", DeliveryStatus.DELIVERED,
                null, Map.of());

        assertThatThrownBy(() -> store.addOrThrow(event))
                .isInstanceOf(DeliveryEventStoreException.class)
                .hasMessage("Failed to record delivery event to Redis")
                .hasCauseInstanceOf(RedisConnectionFailureException.class);
        assertThatCode(() -> store.add(event)).doesNotThrowAnyException();
    }
}
