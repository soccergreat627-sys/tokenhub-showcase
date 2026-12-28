package com.tokenhub.interceptor;

import com.tokenhub.common.AuthContext;
import com.tokenhub.common.RateLimitedException;
import com.tokenhub.common.Ulid;
import com.tokenhub.redis.RateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/** 第三道门：按 key 限，既看问得多快，也看手上还有几个没跑完。排在鉴权后面，因为要先知道是哪把 key。 */
@Component
@RequiredArgsConstructor
public class RateLimitInterceptor implements HandlerInterceptor {

    private static final String SLOT = "tokenhub.slot";

    private final RateLimiter limiter;

    /** 占着的位置：哪把 key、第几号。出门的时候按它还回去。 */
    private record Slot(Long keyId, String requestNo) {}

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        Slot slot = new Slot(AuthContext.current().keyId(), Ulid.next());
        RateLimiter.Decision d = limiter.enter(slot.keyId(), slot.requestNo());
        switch (d.verdict()) {
            case TOO_FAST -> throw RateLimitedException.tooFast(d.limit(), d.waitMillis());
            case TOO_MANY_RUNNING -> throw RateLimitedException.tooManyRunning(d.limit());
            case OK -> { }
        }
        request.setAttribute(SLOT, slot);
        request.setAttribute("tokenhub.slotId",slot.requestNo());
        response.setHeader("X-RateLimit-Limit-Requests", String.valueOf(d.limit()));
        response.setHeader("X-RateLimit-Remaining-Requests", String.valueOf(d.remaining()));
        return true;
    }

    /** 不管成功、失败还是抛了异常，都会走到这里，把位置让出来。 */
    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        if (request.getAttribute(SLOT) instanceof Slot slot) {
            limiter.leave(slot.keyId(), slot.requestNo());
        }
    }
}
