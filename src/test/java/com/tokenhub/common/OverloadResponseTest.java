package com.tokenhub.common;

import com.tokenhub.controller.ChatController;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class OverloadResponseTest {
    private final V1ErrorHandler handler = new V1ErrorHandler();

    @Test
    void nodeBusyHasOnlyOneRetryHeaderAndKeepsCorrelation() {
        var request = new MockHttpServletRequest();
        request.setAttribute(ChatController.REQUEST_ID_ATTR, "check-1");
        var result = handler.tooFast(RateLimitedException.nodeBusy(), request);
        assertThat(result.getStatusCode().value()).isEqualTo(503);
        assertThat(result.getHeaders().get("Retry-After")).containsExactly("2");
        assertThat(result.getHeaders().get("X-Request-Id")).containsExactly("check-1");
        assertThat(result.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(result.getBody().error().requestId()).isEqualTo("check-1");
        assertThat(result.getBody().error().code()).isEqualTo("gateway_busy");
    }

    @Test
    void memberQuotaRetains429AndRoundedDelay() {
        var result = handler.tooFast(RateLimitedException.tooFast(60, 2001), new MockHttpServletRequest());
        assertThat(result.getStatusCode().value()).isEqualTo(429);
        assertThat(result.getHeaders().get("Retry-After")).containsExactly("3");
        assertThat(result.getHeaders().getFirst("X-Request-Id")).isNull();
        assertThat(result.getBody().error().code()).isEqualTo("rate_limited");
    }
}
