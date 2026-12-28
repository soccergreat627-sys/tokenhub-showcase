package com.tokenhub.redis;

import com.tokenhub.entity.UpstreamProvider;
import com.tokenhub.upstream.UpstreamException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class ProviderCooldownTest {
    @Autowired ProviderCooldown cooldown;
    @Autowired StringRedisTemplate redis;

    @Test
    void failureCounterExpiresAndShorterRetryAfterCannotShortenCooldown() {
        UpstreamProvider provider = new UpstreamProvider();
        provider.setId(-Math.abs(System.nanoTime()));
        provider.setName("cooldown-test");
        try {
            cooldown.failed(provider, UpstreamException.badStatus("fixture", 500, null, null));
            assertThat(redis.getExpire("tokenhub:fail:" + provider.getId())).isBetween(290L, 300L);
            cooldown.failed(provider, UpstreamException.badStatus("fixture", 503, null, 120));
            cooldown.failed(provider, UpstreamException.badStatus("fixture", 429, null, 5));
            assertThat(cooldown.secondsLeft(provider.getId())).isBetween(110L, 120L);
            assertThat(cooldown.snapshot(java.util.List.of(provider.getId())).retryLater()).containsExactly(provider.getId());
            assertThat(redis.hasKey("tokenhub:fail:" + provider.getId())).isFalse();
        } finally {
            cooldown.clear(provider.getId());
        }
    }

    @Test
    void retryAfterUpgradesExistingSoftFailureAndCannotBeUndoneByLateFailures() {
        UpstreamProvider provider = new UpstreamProvider();
        provider.setId(-Math.abs(System.nanoTime()));
        provider.setName("retry-after-test");
        var ids = java.util.List.of(provider.getId());
        var broken = UpstreamException.badStatus("fixture", 500, null, null);
        try {
            for (int i = 0; i < 3; i++) cooldown.failed(provider, broken);
            assertThat(cooldown.snapshot(ids).retryLater()).isEmpty();
            cooldown.failed(provider, UpstreamException.badStatus("fixture", 429, null, 5));
            assertThat(cooldown.snapshot(ids).retryLater()).containsExactly(provider.getId());
            for (int i = 0; i < 3; i++) cooldown.failed(provider, broken);
            assertThat(cooldown.snapshot(ids).retryLater()).containsExactly(provider.getId());
            cooldown.clear(provider.getId());
            assertThat(cooldown.snapshot(ids).cooling()).isEmpty();
        } finally {
            cooldown.clear(provider.getId());
        }
    }
}
