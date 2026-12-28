package com.tokenhub.redis;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class KeyCacheTouchTest {
    @Test
    @SuppressWarnings("unchecked")
    void onlySuccessfulTouchesAreCoalescedAndCollisionsReturnToRedis() {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        var cache = new KeyCache(redis, new RedisGuard());
        var ttl = Duration.ofMinutes(1);
        when(ops.setIfAbsent("tokenhub:used:1", "1", ttl)).thenReturn(false, true, false);
        when(ops.setIfAbsent("tokenhub:used:4097", "1", ttl)).thenReturn(true);
        assertThat(cache.firstUseThisMinute(1L)).isFalse();
        assertThat(cache.firstUseThisMinute(1L)).isTrue();
        for (int i = 0; i < 100; i++) assertThat(cache.firstUseThisMinute(1L)).isFalse();
        verify(ops, times(2)).setIfAbsent("tokenhub:used:1", "1", ttl);
        assertThat(cache.firstUseThisMinute(4097L)).isTrue();
        assertThat(cache.firstUseThisMinute(1L)).isFalse();
        verify(ops, times(3)).setIfAbsent("tokenhub:used:1", "1", ttl);
    }
}
