package com.tokenhub.upstream;

import lombok.Getter;

/** 调上游失败。它自己能回答两个问题：换一家可能会好吗？上游收没收我们的钱？ */
@Getter
public class UpstreamException extends RuntimeException {

    /** 连不上 / 发送前已超时 / 超过总时限 / 太久没动静 / 连上了但中途断了 / 上游回了错误码 / 回了 200 但答案没法用 */
    public enum Kind { UNREACHABLE, LOCAL_TIMEOUT, TIMEOUT, STALLED, BROKEN, BAD_STATUS, BAD_RESPONSE }

    private final Kind kind;
    private final int upstreamStatus;     // BAD_STATUS 时是上游返回的状态码，其他情况 0
    private final String upstreamMessage; // 上游自己说的原因，没有就是 null。只给管理员看；请求自己写错时才转给成员

    private final Integer retryAfterSeconds; // 上游说"几秒以后再来"，没说就是 null
    private final boolean filtered;

    private UpstreamException(Kind kind, int upstreamStatus, String upstreamMessage, Integer retryAfterSeconds, String message, Throwable cause, boolean filtered) {
        super(message, cause);
        this.kind = kind;
        this.upstreamStatus = upstreamStatus;
        this.upstreamMessage = upstreamMessage;
        this.retryAfterSeconds = retryAfterSeconds;
        this.filtered = filtered;
    }

    public UpstreamException(Kind kind, String message, Throwable cause) {
        this(kind, 0, null, null, message, cause, false);
    }

    /** 上游回了错误码。 */
    public static UpstreamException badStatus(String provider, int status, String upstreamMessage, Integer retryAfterSeconds) {
        return new UpstreamException(Kind.BAD_STATUS, status, upstreamMessage, retryAfterSeconds, provider + " returned HTTP " + status, null, false);
    }

    /** HTTP 200 内的过滤结果也不换渠道，供应商是否计费仍未知。 */
    static UpstreamException filtered(String provider) {
        return filtered(provider, 200);
    }

    static UpstreamException filtered(String provider, int status) {
        return new UpstreamException(Kind.BAD_RESPONSE, status, "the model filtered this request", null,
                provider + " filtered the answer", null, true);
    }

    /** 请求自己写错了，换谁都一样。 */
    public boolean isRequestFault() {
        return filtered || (kind == Kind.BAD_STATUS && (upstreamStatus == 400 || upstreamStatus == 413 || upstreamStatus == 422));
    }

    /** 换一家可能会好吗？总时限用完了，或者请求自己写错了，就别换了。 */
    public boolean isRetryable() {
        return kind != Kind.TIMEOUT && kind != Kind.LOCAL_TIMEOUT && !isRequestFault();
    }

    /** 上游收没收我们的钱，说不清：请求已经发到它那边了，但没拿到能对上的结果。 */
    public boolean isBillingUnknown() {
        return kind == Kind.TIMEOUT || kind == Kind.STALLED || kind == Kind.BROKEN || kind == Kind.BAD_RESPONSE;
    }
}
