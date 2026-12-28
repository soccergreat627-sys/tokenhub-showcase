package com.tokenhub.interceptor;

import com.tokenhub.common.RateLimitedException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.concurrent.Semaphore;

/** Per-process bound for synchronous paid calls only. No waiting room or cross-node coordination. */
@Component
public final class NodeCapacityInterceptor implements HandlerInterceptor {
    private static final String HELD = NodeCapacityInterceptor.class.getName() + ".held";
    private final Semaphore permits;
    private final Counter rejected;

    public NodeCapacityInterceptor(@Value("${tokenhub.limits.node-running:64}") int limit,
                                   MeterRegistry metrics) {
        if (limit < 1) throw new IllegalArgumentException("tokenhub.limits.node-running must be positive");
        permits = new Semaphore(limit);
        rejected = metrics.counter("tokenhub.admission.rejected");
        metrics.gauge("tokenhub.admission.active", permits, p -> limit - p.availablePermits());
        metrics.gauge("tokenhub.admission.limit", permits, p -> limit);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!permits.tryAcquire()) {
            rejected.increment();
            throw RateLimitedException.nodeBusy();
        }
        request.setAttribute(HELD, Boolean.TRUE);
        return true;
    }

    // Spring unwinds preceding interceptors even if a later preHandle (e.g. Redis) throws.
    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        if (Boolean.TRUE.equals(request.getAttribute(HELD))) {
            request.removeAttribute(HELD);
            permits.release();
        }
    }
}
