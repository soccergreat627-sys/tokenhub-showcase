package com.tokenhub.redis;

import com.tokenhub.common.Principal;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * 用法三：缓存密钥的定位信息。最终权限在数据库校验，命中缓存也不能跳过。
 * tokenhub:key:{key的哈希}   值是 "成员id:角色:key的id"，最多放 60 秒
 * tokenhub:used:{key的id}    一分钟只有第一个请求能放进去，用来控制"最近使用时间"多久写一次库
 */
@Component
@RequiredArgsConstructor
public class KeyCache {

    private static final Duration TTL = Duration.ofSeconds(60);

    private final StringRedisTemplate redis;
    private final RedisGuard guard;
    private record Touch(long id, long at) {}
    // Suppresses only redundant last-used writes. Never used for identity, permissions or rate limits.
    // A collision falls through to Redis, so memory is bounded even when key churn is high.
    private final AtomicReferenceArray<Touch> recent = new AtomicReferenceArray<>(4096);

    /** 没有就是 null，调用方去查库。 */
    public Principal get(String keyHash) {
        String v = guard.call("key cache read", null, () -> redis.opsForValue().get(cacheKey(keyHash)));
        if (v == null) {
            return null;
        }
        String[] parts = v.split(":", -1);
        if (parts.length != 3 || !("ADMIN".equals(parts[1]) || "MEMBER".equals(parts[1]))) return null;
        try {
            long user = Long.parseLong(parts[0]);
            long key = Long.parseLong(parts[2]);
            return user > 0 && key > 0 ? new Principal(user, parts[1], key, keyHash) : null;
        } catch (NumberFormatException invalidEntry) {
            return null;
        }
    }

    /** 只存核验通过的。key 快过期的话，缓存不能活得比它久。 */
    public void put(String keyHash, Principal who, LocalDateTime keyExpiresAtUtc) {
        Duration ttl = TTL;
        if (keyExpiresAtUtc != null) {
            Duration left = Duration.between(LocalDateTime.now(ZoneOffset.UTC), keyExpiresAtUtc);
            ttl = left.compareTo(TTL) < 0 ? left : TTL;
        }
        if (ttl.isPositive()) {
            Duration time = ttl;
            guard.call("key cache write", null, () -> {
                redis.opsForValue().set(cacheKey(keyHash), who.userId() + ":" + who.role() + ":" + who.keyId(), time);
                return null;
            });
        }
    }

    public void evict(List<String> keyHashes) {
        if (!keyHashes.isEmpty()) {
            guard.call("key cache evict", null, () -> redis.delete(keyHashes.stream().map(KeyCache::cacheKey).toList()));
        }
    }

    /** SETNX：这一分钟里第一个来的返回 true。Redis 挂了返回 false，"最近使用时间"少记几次没关系。 */
    public boolean firstUseThisMinute(Long keyId) {
        long before = System.nanoTime();
        int slot = Long.hashCode(keyId) & (recent.length() - 1);
        Touch previous = recent.get(slot);
        if (previous != null && previous.id() == keyId && before - previous.at() < TTL.toNanos()) return false;
        boolean first = Boolean.TRUE.equals(guard.call("last used", false,
                () -> redis.opsForValue().setIfAbsent("tokenhub:used:" + keyId, "1", TTL)));
        // Only the node that won SETNX knows the start of the window. A failed SETNX may expire immediately.
        if (first) recent.set(slot, new Touch(keyId, before));
        return first;
    }

    private static String cacheKey(String keyHash) {
        return "tokenhub:key:" + keyHash;
    }
}
