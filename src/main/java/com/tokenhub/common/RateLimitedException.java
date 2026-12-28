package com.tokenhub.common;

import lombok.Getter;
import org.springframework.http.HttpStatus;

/** 被限流拦下了。带着"几秒以后再来"，会放进响应头 Retry-After，SDK 看到会自己等。 */
@Getter
public class RateLimitedException extends BizException {

    private final long retryAfterSeconds;

    private RateLimitedException(String code, String message, long retryAfterSeconds) {
        this(HttpStatus.TOO_MANY_REQUESTS, code, message, retryAfterSeconds);
    }

    private RateLimitedException(HttpStatus status, String code, String message, long retryAfterSeconds) {
        super(status, code, message);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    /** Node saturation is temporary server overload, not a customer's 429 quota violation. */
    public static RateLimitedException nodeBusy() {
        return new RateLimitedException(HttpStatus.SERVICE_UNAVAILABLE, "GATEWAY_BUSY",
                "gateway at capacity, retry later", 2);
    }

    /** 问得太快。 */
    public static RateLimitedException tooFast(int perMinute, long waitMillis) {
        return new RateLimitedException("RATE_LIMITED", "too many requests: at most " + perMinute + " per minute",
                Math.max(1, Math.ceilDiv(waitMillis, 1000L)));
    }

    /** 手上没跑完的太多。什么时候跑完说不准，让他过两秒再看看。 */
    public static RateLimitedException tooManyRunning(int running) {
        return new RateLimitedException("TOO_MANY_RUNNING", "too many requests at the same time: at most " + running + " may be running", 2);
    }

    public static RateLimitedException login(long waitMillis) {
        return new RateLimitedException("SLOW_DOWN", "请稍后再登录", Math.max(1, Math.ceilDiv(waitMillis, 1000L)));
    }
}
