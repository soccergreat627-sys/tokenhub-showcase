package com.tokenhub.interceptor;

import com.tokenhub.common.RateLimitedException;
import com.tokenhub.redis.RateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

/**
 * 第一道门：按 IP 限。排在鉴权前面，乱编 key 来刷的人，连数据库都碰不到。
 * 限制直连地址。在回环代理后这等于整个入口的预算，真实客户端的独立配额由可信入口处理。
 * 停止请求独立计数，仍通过后续会话与本人订单校验。
 */
@Component
@RequiredArgsConstructor
public class IpLimitInterceptor implements HandlerInterceptor {

    private final RateLimiter limiter;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String route = String.valueOf(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
        boolean stop = "POST".equals(request.getMethod()) &&
                ("/api/me/requests/{rid}/stop".equals(route) || "/api/me/requests/stop-pending".equals(route));
        RateLimiter.Decision d = stop ? limiter.stopFromIp(request.getRemoteAddr()) :
                limiter.fromIp(request.getRemoteAddr());
        if (!d.allowed()) {
            throw RateLimitedException.tooFast(d.limit(), d.waitMillis());
        }
        return true;
    }
}
