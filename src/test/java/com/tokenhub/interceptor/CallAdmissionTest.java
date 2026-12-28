package com.tokenhub.interceptor;

import com.tokenhub.common.AuthContext;
import com.tokenhub.common.Principal;
import com.tokenhub.common.RateLimitedException;
import com.tokenhub.redis.RateLimiter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class CallAdmissionTest {
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final NodeCapacityInterceptor node = new NodeCapacityInterceptor(1, metrics);
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final MockHttpServletResponse response = new MockHttpServletResponse();
    private final RateLimiter limiter = mock(RateLimiter.class);
    private final RateLimitInterceptor rate = new RateLimitInterceptor(limiter);

    private String admit() {
        node.preHandle(request, response, this);
        when(limiter.enter(eq(8L), anyString())).thenReturn(
                new RateLimiter.Decision(RateLimiter.Verdict.OK, 60, 59, 0));
        AuthContext.set(new Principal(7L, "MEMBER", 8L));
        try {
            rate.preHandle(request, response, this);
            return CallAdmission.slotId(request);
        } finally {
            AuthContext.clear();
        }
    }

    private void complete() {
        rate.afterCompletion(request, response, this, null);
        node.afterCompletion(request, response, this, null);
    }

    @Test
    void transferredSlotsRemainOccupiedAfterHttpCompletionUntilGenerationEnds() {
        String slot = admit();
        assertThat(slot).isNotBlank();
        Runnable release = CallAdmission.transfer(request);
        complete();
        verify(limiter, never()).leave(8L, slot);
        assertThatThrownBy(() -> node.preHandle(new MockHttpServletRequest(), response, this))
                .isInstanceOf(RateLimitedException.class);
        release.run();
        release.run();
        verify(limiter).leave(8L, slot);
        assertThat(metrics.get("tokenhub.admission.active").gauge().value()).isZero();
    }

    @Test
    void synchronousRequestsAndValidationErrorsReleaseBothSlotsOnCompletion() {
        String slot = admit();
        complete();
        verify(limiter).leave(8L, slot);
        assertThat(metrics.get("tokenhub.admission.active").gauge().value()).isZero();
    }

    @Test
    void keyCleanupFailureCannotLeakOrOverReleaseTheNodeSlot() {
        node.preHandle(request, response, this);
        CallAdmission.current(request).key("slot", () -> { throw new IllegalStateException(); });
        Runnable release = CallAdmission.transfer(request);
        assertThatThrownBy(release::run).isInstanceOf(IllegalStateException.class);
        release.run();
        assertThat(metrics.get("tokenhub.admission.active").gauge().value()).isZero();
    }
}
