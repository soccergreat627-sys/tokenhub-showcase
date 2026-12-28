package com.tokenhub.redis;

import com.tokenhub.entity.UpstreamProvider;
import com.tokenhub.mapper.UpstreamProviderMapper;
import com.tokenhub.upstream.UpstreamException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 用法一：上游冷却。坏掉的上游歇一会儿，歇的时候选路会绕开它。
 * tokenhub:cool:{上游id}  这个键存在，就是正在冷却；过期了，自动恢复
 * tokenhub:fail:{上游id}  连续失败了几次；成功一次就删掉
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ProviderCooldown {

    private static final int FAILURES_BEFORE_COOLDOWN = 3;
    private static final Duration AFTER_FAILURES = Duration.ofSeconds(60);
    private static final Duration FORGET_FAILURES = Duration.ofSeconds(300);
    private static final int DEFAULT_RETRY_AFTER = 30;
    private static final int MAX_RETRY_AFTER = 300;

    // 每个脚本只操作一把键。进程中途退出也不会留下永不过期的连续失败计数。
    private static final DefaultRedisScript<Long> COUNT_FAILURE = new DefaultRedisScript<>("""
            local count = redis.call('INCR', KEYS[1])
            redis.call('EXPIRE', KEYS[1], ARGV[1])
            return count
            """, Long.class);
    // 并发的短冷却不能覆盖之前仍然生效的长 Retry-After。
    private static final DefaultRedisScript<Long> EXTEND_COOLDOWN = new DefaultRedisScript<>("""
            local old = redis.call('GET', KEYS[1])
            local ttl = redis.call('PTTL', KEYS[1])
            local wasBusy = old == '429' or old == '503'
            local nowBusy = ARGV[2] == '429' or ARGV[2] == '503'
            if wasBusy and not nowBusy then return 0 end
            if ttl >= tonumber(ARGV[1]) then
                if nowBusy and not wasBusy then redis.call('SET', KEYS[1], ARGV[2], 'PX', ttl) end
                return 0
            end
            redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[1])
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final RedisGuard guard;
    private final UpstreamProviderMapper providerMapper;

    /** 这几家里，谁正在冷却？一次问完。Redis 挂了就当都没在冷却。 */
    public Set<Long> coolingAmong(List<Long> providerIds) {
        return snapshot(providerIds).cooling();
    }

    /** 冷却快照。普通失败可以做最后一次探测，限流或明确要求等待的渠道不能探测。 */
    public record Snapshot(Set<Long> cooling, Set<Long> retryLater) {}

    public Snapshot snapshot(List<Long> providerIds) {
        List<String> values = guard.call("cooldown check", null,
                () -> redis.opsForValue().multiGet(providerIds.stream().map(ProviderCooldown::coolKey).toList()));
        Set<Long> cooling = new HashSet<>();
        Set<Long> retryLater = new HashSet<>();
        for (int i = 0; values != null && i < values.size(); i++) {
            if (values.get(i) != null) {
                cooling.add(providerIds.get(i));
                if ("429".equals(values.get(i)) || "503".equals(values.get(i))) retryLater.add(providerIds.get(i));
            }
        }
        return new Snapshot(Set.copyOf(cooling), Set.copyOf(retryLater));
    }

    /** 还要歇几秒，0 表示没在冷却。给管理页面看。 */
    public long secondsLeft(Long providerId) {
        Long ttl = guard.call("cooldown time left", 0L, () -> redis.getExpire(coolKey(providerId)));
        return ttl == null ? 0 : Math.max(ttl, 0);
    }

    /** 成功了：之前的失败一笔勾销。 */
    public void succeeded(Long providerId) {
        guard.call("cooldown reset", null, () -> redis.delete(failKey(providerId)));
    }

    /** 失败了：看是哪种失败，决定要不要让它歇着。 */
    public void failed(UpstreamProvider provider, UpstreamException e) {
        int status = e.getUpstreamStatus();
        if (e.isRequestFault() || status == 404) {
            return;                                                        // 不是它的错
        }
        if (status == 401 || status == 402) {                              // 钥匙坏了或者没余额了，歇多久都没用。403 常常只是不让用这一个模型，算普通的失败
            disable(provider, status);
        } else if (status == 429 || (status == 503 && e.getRetryAfterSeconds() != null)) {
            int seconds = e.getRetryAfterSeconds() == null ? DEFAULT_RETRY_AFTER : e.getRetryAfterSeconds();
            cool(provider, Duration.ofSeconds(Math.clamp(seconds, 1, MAX_RETRY_AFTER)), String.valueOf(status));
        } else {
            Long failures = guard.call("failure count", 0L, () -> redis.execute(COUNT_FAILURE,
                    List.of(failKey(provider.getId())), Long.toString(FORGET_FAILURES.toSeconds())));
            if (failures != null && failures >= FAILURES_BEFORE_COOLDOWN) {
                cool(provider, AFTER_FAILURES, failures + " failures in a row");
            }
        }
    }

    /** 管理员重新启用时，从头开始算。 */
    public void clear(Long providerId) {
        guard.call("cooldown clear", null, () -> redis.delete(List.of(coolKey(providerId), failKey(providerId))));
    }

    private void cool(UpstreamProvider provider, Duration time, String why) {
        Long changed = guard.call("cooldown", 0L, () -> {
            Long result = redis.execute(EXTEND_COOLDOWN, List.of(coolKey(provider.getId())), Long.toString(time.toMillis()), why);
            redis.delete(failKey(provider.getId()));
            return result;
        });
        if (Long.valueOf(1).equals(changed)) {
            log.warn("provider {} cools down for {} s: {}", provider.getName(), time.toSeconds(), why);
        }
    }

    private void disable(UpstreamProvider provider, int status) {
        if(providerMapper.disableCurrent(provider.getId(),provider.getGeneration()==null?0L:provider.getGeneration())!=1) return;
        log.error("provider {} answered {}, disabled until an admin looks at its key or balance", provider.getName(), status);
    }

    private static String coolKey(Long providerId) {
        return "tokenhub:cool:" + providerId;
    }

    private static String failKey(Long providerId) {
        return "tokenhub:fail:" + providerId;
    }
}
