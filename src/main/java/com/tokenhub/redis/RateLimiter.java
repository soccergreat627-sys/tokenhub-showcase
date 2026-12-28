package com.tokenhub.redis;

import com.tokenhub.common.Ulid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * 用法二：限流，一共三道。
 * tokenhub:ip:{地址}         一个 IP 一分钟最多来多少次，在核验 key 之前就数，挡住乱刷的人
 * tokenhub:rate:{key的id}    一把 key 一分钟最多问多少次，管的是"问得多快"
 * tokenhub:running:{key的id} 一把 key 同时最多有几个没跑完，管的是"手上压了多少"
 * 键名里的花括号是给 Redis 集群看的：括号里一样，两个键就在同一台机器上，一段 Lua 才能同时操作它们。
 */
@Component
public class RateLimiter {

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> WINDOW = script("lua/rate_limit.lua");
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> ENTER = script("lua/enter.lua");
    private static final Duration MINUTE = Duration.ofMinutes(1);

    private final StringRedisTemplate redis;
    private final RedisGuard guard;
    private final boolean requireRedis;
    private final int ipPerMinute;
    private final int stopPerMinute;
    private final int loginPerMinute;
    private final int keyPerMinute;
    private final int keyRunning;
    private final Duration longestRun;

    public RateLimiter(StringRedisTemplate redis, RedisGuard guard,
                       @Value("${tokenhub.limits.require-redis:true}") boolean requireRedis,
                       @Value("${tokenhub.limits.login-per-minute:15}") int loginPerMinute,
                       @Value("${tokenhub.limits.ip-per-minute}") int ipPerMinute,
                       @Value("${tokenhub.limits.stop-per-minute:600}") int stopPerMinute,
                       @Value("${tokenhub.limits.key-per-minute}") int keyPerMinute,
                       @Value("${tokenhub.limits.key-running}") int keyRunning,
                       @Value("${tokenhub.upstream.request-timeout-seconds}") long requestTimeoutSeconds,
                       @Value("${tokenhub.stream.max-seconds}") long streamSeconds) {
        this.redis = redis;
        this.requireRedis = requireRedis;
        this.guard = guard;
        if (stopPerMinute < 1 || loginPerMinute < 1 || ipPerMinute < 1 || keyPerMinute < 1 || keyRunning < 1)
            throw new IllegalArgumentException("tokenhub.limits values must be positive");
        this.loginPerMinute = loginPerMinute;
        this.stopPerMinute = stopPerMinute;
        this.ipPerMinute = ipPerMinute;
        this.keyPerMinute = keyPerMinute;
        this.keyRunning = keyRunning;
        this.longestRun = Duration.ofSeconds(Math.max(requestTimeoutSeconds, streamSeconds) + 120);  // 多给 2 分钟：成员连着却不收，往他那边写最多会卡 60 秒
    }

    public enum Verdict { OK, TOO_FAST, TOO_MANY_RUNNING }

    /** 放不放行、上限多少、这一分钟还剩几次、要等多少毫秒。 */
    public record Decision(Verdict verdict, int limit, long remaining, long waitMillis) {
        public boolean allowed() {
            return verdict == Verdict.OK;
        }
    }

    public Decision stopFromIp(String ip) {
        return window("tokenhub:stop-ip:" + ip, stopPerMinute, MINUTE);
    }

    public Decision fromIp(String ip) {
        return window("tokenhub:ip:" + ip, ipPerMinute, MINUTE);
    }

    /** 一把 key 进门。放行以后一定要调 leave，不然它会一直算作"没跑完"。 */
    public Decision enter(Long apiKeyId, String requestNo) {
        return enter(apiKeyId.toString(), requestNo, keyRunning, longestRun, keyPerMinute, MINUTE);
    }

    /** 跑完了，不管成功还是失败，都从"没跑完"里划掉。 */
    public void leave(Long apiKeyId, String requestNo) {
        leave(apiKeyId.toString(), requestNo);
    }

    /** 网关重启了：上一次没跑完的都已经死了，没人来划掉它们，占着的位置全清掉。 */
    public void forgetRunning() {
        guard.call("rate limit reset", null, () -> {
            try (Cursor<String> keys = redis.scan(ScanOptions.scanOptions().match("tokenhub:running:*").build())) {
                keys.forEachRemaining(redis::delete);
            }
            return null;
        });
    }

    public Decision login(String ip) {
        // 登录成功还需要在 Redis 创建会话。存储不可用时，在密码计算前统一返回 503。
        var reply = guard.call("login rate limit", null, () -> redis.execute(WINDOW,
                List.of("tokenhub:login-limit:" + ip), String.valueOf(loginPerMinute),
                String.valueOf(MINUTE.toMillis()), Ulid.next()));
        if (reply == null) throw com.tokenhub.common.BizException.serviceUnavailable(
                "SESSION_STORE_UNAVAILABLE", "登录服务暂时不可用，请稍后重试");
        return decide(loginPerMinute, loginPerMinute, reply);
    }

    Decision window(String key, int limit, Duration length) {
        return decide(limit, limit, guard.call("rate limit", null, () -> redis.execute(WINDOW, List.of(key),
                String.valueOf(limit), String.valueOf(length.toMillis()), Ulid.next())));
    }

    Decision enter(String who, String requestNo, int running, Duration longestRun, int perWindow, Duration length) {
        var reply = guard.call("rate limit", null, () -> redis.execute(ENTER,
                List.of(runningKey(who), "tokenhub:rate:{" + who + "}"),
                String.valueOf(running), String.valueOf(longestRun.toMillis()),
                String.valueOf(perWindow), String.valueOf(length.toMillis()), requestNo));
        if (reply == null && requireRedis) {
            throw com.tokenhub.common.BizException.serviceUnavailable(
                    "RATE_STORE_UNAVAILABLE", "暂时无法校验调用限额，请稍后重试");
        }
        return decide(perWindow, running, reply);
    }

    void leave(String who, String requestNo) {
        guard.call("rate limit release", null, () -> redis.opsForZSet().remove(runningKey(who), requestNo));
    }

    @SuppressWarnings("unchecked")
    private static Decision decide(int limit, int running, List<?> reply) {
        if (reply == null) {
            return new Decision(Verdict.OK, limit, limit, 0);                  // 仅 IP 前置检查或明确允许降级的 SDK 请求
        }
        List<Long> r = (List<Long>) reply;
        return switch (r.get(0).intValue()) {
            case 1 -> new Decision(Verdict.OK, limit, r.get(1), 0);
            case 0 -> new Decision(Verdict.TOO_FAST, limit, 0, r.get(2));
            default -> new Decision(Verdict.TOO_MANY_RUNNING, running, 0, 0);
        };
    }

    private static String runningKey(String who) {
        return "tokenhub:running:{" + who + "}";
    }

    @SuppressWarnings("rawtypes")
    private static DefaultRedisScript<List> script(String path) {
        return PackagedLua.load(path, List.class);
    }
}
