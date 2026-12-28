package com.tokenhub.upstream;

import com.tokenhub.billing.BailianMetering;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderEvidenceTest {
    private final JsonMapper mapper = new JsonMapper();

    @Test void interimTaskIdSurvivesStopWithoutInventingFinalUsage() {
        try (var stream = start("task-007")) {
            stream.interruptRead();
            assertThat(stream.responseId()).isEqualTo("task-007");
            assertThat(stream.reported()).isNull();
        }
    }

    @Test void bailianUsesTheAuditHeaderAndRejectsInvalidValues() {
        String header="754a77c1-a2ac-4478-97db-dfca8df76788";
        try (var stream=start("chatcmpl-"+header)) {
            var policy = new BailianMetering("");
            var good = HttpHeaders.of(Map.of("X-Request-Id", List.of(header)), (k, v) -> true);
            var bad = HttpHeaders.of(Map.of("x-request-id", List.of(header + "-truncated")), (k, v) -> true);
            var ambiguous = HttpHeaders.of(Map.of("x-request-id", List.of(header, header)), (k, v) -> true);
            policy.auditRequestId(good).ifPresent(stream::useAuditId);
            assertThat(policy.auditRequestId(bad)).isEmpty();
            assertThat(policy.auditRequestId(ambiguous)).isEmpty();
            stream.interruptRead();
            assertThat(stream.responseId()).isEqualTo(header);
            assertThat(stream.reported()).isNull();
        }
    }

    @Test void neverTruncateTwoDifferentIdsToTheSameKey() {
        try (var stream = start("x".repeat(129))) {
            assertThat(stream.responseId()).isNull();
        }
    }

    private UpstreamStream start(String id) {
        String data = """
                data: {"id":"%s","choices":[{"delta":{"content":"a"}}],"usage":{"prompt_tokens":3,"completion_tokens":1}}

                """.formatted(id);
        long limit=Duration.ofSeconds(10).toNanos();
        var stream = new UpstreamStream(new ByteArrayInputStream(data.getBytes(StandardCharsets.UTF_8)),
                "local", System.nanoTime()+limit, limit, mapper);
        stream.waitForFirstWord();
        return stream;
    }

    @Test void partialCountersAreNotInvoicesOrPublishedUsage() {
        String input = """
                data: {"choices":[{"delta":{"content":"x"}}],"usage":{"prompt_tokens":21,"completion_tokens":1}}

                data: {"choices":[{"delta":{"content":"y"}}],"usage":{"prompt_tokens":21,"completion_tokens":2}}

                data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

                data: [DONE]

                """;
        long limit = Duration.ofSeconds(10).toNanos();
        try (var stream = new UpstreamStream(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                "glm", System.nanoTime()+limit, limit, mapper, true)) {
            stream.waitForFirstWord();
            assertThat(stream.takeInitialPage().getFirst().json().has("usage")).isFalse();
            assertThat(stream.next().json().has("usage")).isFalse();
            assertThat(stream.partialUsageNote()).isEqualTo("interim_usage prompt=21 completion=2");
            stream.next();
            assertThat(stream.next()).isNull();
            assertThat(stream.reported()).isNull();
        }
    }

    @Test void zeroOutputReceiptIsPreservedIfStopOrEofPrecedesDone() {
        String frame = """
                data: {"id":"empty","choices":[{"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":0,"total_tokens":10}}

                """;
        for (boolean stop : new boolean[]{true,false}) {
            long t = Duration.ofSeconds(5).toNanos();
            try (var stream = new UpstreamStream(new ByteArrayInputStream(frame.getBytes(StandardCharsets.UTF_8)),
                    "glm", System.nanoTime()+t, t, mapper, true)) {
                stream.waitForFirstWord();
                if (stop) stream.interruptRead();
                assertThat(stream.next().text()).isEmpty();
                org.assertj.core.api.Assertions.assertThatThrownBy(stream::next).isInstanceOf(UpstreamException.class);
                assertThat(stream.reported()).isEqualTo(new UpstreamResult(null,10,0,"empty"));
            }
        }
    }

    @Test void onlyZhipuStreamsRequestCounters() {
        var body = mapper.createObjectNode().put("stream", true);
        var converted = OpenAiCompatibleClient.bodyForAttempt("https://open.bigmodel.cn/api/paas/v4", "audit", body);
        assertThat(converted.path("stream_options").path("chunk_include_usage").asBoolean()).isTrue();
        assertThat(converted.path("stream_options").path("include_usage").asBoolean()).isTrue();
        assertThat(OpenAiCompatibleClient.bodyForAttempt("https://OPEN.BIGMODEL.CN:443/api/paas/v4", "audit", body))
                .isEqualTo(converted);
        assertThat(body.has("stream_options")).isFalse();
        assertThat(OpenAiCompatibleClient.bodyForAttempt("https://example.org/v1", "id", body)).isSameAs(body);
    }

    @Test void verifySupplierTotalsWithoutIntegerOverflow() {
        var root = mapper.createObjectNode();
        var usage = root.putObject("usage").put("prompt_tokens", 4).put("completion_tokens", 2);
        assertThat(Usage.in(root)).isEqualTo(new Usage(4,2));
        usage.put("total_tokens", 5);
        assertThat(Usage.in(root)).isNull();
        usage.put("total_tokens", 6);
        assertThat(Usage.in(root)).isEqualTo(new Usage(4,2));
        usage.put("prompt_tokens", Integer.MAX_VALUE).put("total_tokens", 1);
        assertThat(Usage.in(root)).isNull();
    }
}
