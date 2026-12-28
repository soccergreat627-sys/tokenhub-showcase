package com.tokenhub.upstream;

import com.tokenhub.entity.UpstreamProvider;
import com.tokenhub.upstream.UpstreamException.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

class UpstreamProtocolTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String TEXT = "data: {\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}\r\n\r\n";
    private static final String USAGE = "\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":1}";
    private static final String TRAILER = "data: {\"choices\":[]," + USAGE + "}\n\n";
    private static final String DONE = "data: [DONE]\n\n";
    private static final long TIMEOUT = Duration.ofSeconds(30).toNanos();

    private static String finish(String reason) {
        return "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"" + reason + "\"}]}\n\n";
    }

    private static UpstreamStream stream(String data) {
        return new UpstreamStream(new ByteArrayInputStream(data.getBytes(StandardCharsets.UTF_8)), "fixture",
                System.nanoTime() + TIMEOUT, TIMEOUT, JSON);
    }

    @Test
    void onlyTheOfficialZhipuEndpointGetsAnAttemptIdInTheBody() {
        String endpoint = "https://open.bigmodel.cn/api/paas/v4";
        var body = JSON.createObjectNode().put("model", "glm-4-flashx").put("stream", true);
        var first = OpenAiCompatibleClient.bodyForAttempt(endpoint, "attempt-a", body);
        var second = OpenAiCompatibleClient.bodyForAttempt(endpoint, "attempt-b", body);
        assertThat(first.path("request_id").asString()).isEqualTo("attempt-a");
        assertThat(second.path("request_id").asString()).isEqualTo("attempt-b");
        assertThat(first.path("stream").asBoolean()).isTrue();
        assertThat(body.has("request_id")).isFalse();

        for (String other : new String[]{"https://other.example/api/paas/v4", endpoint + "/",
                "http://open.bigmodel.cn/api/paas/v4", "https://open.bigmodel.cn.example/api/paas/v4"}) {
            var next = OpenAiCompatibleClient.bodyForAttempt(other, "attempt-c", body);
            assertThat(next.has("request_id")).as(other).isFalse();
            assertThat(next).isEqualTo(body);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"choices\":[],\"prompt_filter_results\":[]}", "{\"choices\":[],\"usage\":{}}",
            "{\"choices\":[],\"usage\":null}"})
    void metadataFramesDoNotCauseRetryOrEraseValidTerminalUsage(String frame) {
        String metadata = "data: " + frame + "\n\n";
        try (var stream = stream(metadata + TEXT + finish("stop") + TRAILER + metadata + DONE)) {
            stream.waitForFirstWord();
            assertThat(stream.next().text()).isEqualTo("hello");
            stream.next();
            stream.next();
            assertThat(stream.next()).isNull();
            assertThat(stream.result().completionTokens()).isEqualTo(1);
        }
    }

    @Test
    void newTextStillInvalidatesTheEarlierCounterWhenItsOwnUsageIsEmpty() {
        String nextText = "data: {\"choices\":[{\"delta\":{\"content\":\"more\"}}],\"usage\":{}}\n\n";
        try (var stream = stream(TEXT + TRAILER + nextText + finish("stop") + DONE)) {
            while (stream.next() != null) { }
            assertThat(stream.isWhole()).isTrue();
            assertThat(stream.result()).isNull();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"code\":\"content_filter\"}", "{\"type\":\"content_policy_violation\"}",
            "{\"innererror\":{\"code\":\"ResponsibleAIPolicyViolation\"}}", "{\"code\":1301}", "{\"code\":\"1301\"}"})
    void structuredFilterErrorsAreNotRetriedEvenWithEmptyChoices(String error) {
        assertThat(ChatPayload.filtered(JSON.readTree(error))).isTrue();
        var json = JSON.readTree("{\"choices\":[],\"error\":" + error + "}");
        assertThatExceptionOfType(UpstreamException.class).isThrownBy(() -> ChatPayload.read(json, "fixture", false))
                .satisfies(UpstreamProtocolTest::assertFiltered);
        try (var stream = stream("data: {\"choices\":[],\"error\":" + error + "}\n\n" + DONE)) {
            assertThatExceptionOfType(UpstreamException.class).isThrownBy(stream::waitForFirstWord)
                    .satisfies(UpstreamProtocolTest::assertFiltered);
        }
    }

    private static void assertFiltered(UpstreamException e) {
        assertThat(e.isFiltered()).isTrue();
        assertThat(e.isRetryable()).isFalse();
        assertThat(e.isRequestFault()).isTrue();
        assertThat(e.isBillingUnknown()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"message\":\"content_filter sensitive 1301\"}", "{\"code\":1301.5}",
            "{\"code\":4294968597}", "{\"code\":\"13010\"}", "{\"type\":\"1301\"}"})
    void filterRequiresAnExactStructuredSignal(String error) {
        assertThat(ChatPayload.filtered(JSON.readTree(error))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"stop", "length"})
    void validFinishAndIndependentUsageFrame(String reason) {
        try (var stream = stream(TEXT + finish(reason) + TRAILER + DONE)) {
            stream.waitForFirstWord();
            assertThat(stream.next().text()).isEqualTo("hello");
            assertThat(stream.next().text()).isEmpty();
            assertThat(stream.result()).isNull();
            stream.next();
            assertThat(stream.next()).isNull();
            assertThat(stream.result().completionTokens()).isEqualTo(1);
            assertThat(stream.hitOutputLimit()).isEqualTo("length".equals(reason));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"aborted", "insufficient_system_resource", "error", "unexpected_status", "cancelled"})
    void abnormalFinishInvalidatesPriorUsage(String reason) {
        try (var stream = stream(TEXT + TRAILER + finish(reason) + DONE)) {
            stream.next();
            stream.next();
            assertThatExceptionOfType(UpstreamException.class).isThrownBy(stream::next);
            assertThat(stream.isWhole()).isFalse();
            assertThat(stream.result()).isNull();
        }
    }

    @Test
    void networkErrorIsAnInterruptedAnswerEvenWithUsage() {
        var json = JSON.readTree("{\"choices\":[{\"message\":{\"content\":\"partial\"},"
                + "\"finish_reason\":\"network_error\"}]," + USAGE + "}");
        assertThatExceptionOfType(UpstreamException.class).isThrownBy(() -> ChatPayload.read(json, "fixture", false))
                .satisfies(e -> assertThat(e.getKind()).isEqualTo(Kind.BROKEN));
        try (var stream = stream(TEXT + TRAILER + finish("network_error") + DONE)) {
            stream.next();
            stream.next();
            assertThatExceptionOfType(UpstreamException.class).isThrownBy(stream::next)
                    .satisfies(e -> assertThat(e.getKind()).isEqualTo(Kind.BROKEN));
            assertThat(stream.isWhole()).isFalse();
            assertThat(stream.reported()).isNull();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"content_filter", "sensitive"})
    void contentFilterDoesNotTriggerFailoverOrAssumeZeroCost(String reason) {
        var json = JSON.readTree("{\"choices\":[{\"message\":{\"content\":\"partial\"},\"finish_reason\":\""
                + reason + "\"}]," + USAGE + "}");
        assertThatExceptionOfType(UpstreamException.class).isThrownBy(() -> ChatPayload.read(json, "fixture", false))
                .satisfies(UpstreamProtocolTest::assertFiltered);
        try (var stream = stream(finish(reason) + DONE)) {
            assertThatExceptionOfType(UpstreamException.class).isThrownBy(stream::waitForFirstWord)
                    .satisfies(UpstreamProtocolTest::assertFiltered);
        }
        try (var stream = stream(TEXT + TRAILER + finish(reason) + DONE)) {
            stream.next();
            stream.next();
            assertThatExceptionOfType(UpstreamException.class).isThrownBy(stream::next)
                    .satisfies(UpstreamProtocolTest::assertFiltered);
            assertThat(stream.isWhole()).isFalse();
            assertThat(stream.reported()).isNull();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"data: {\"error\":{\"message\":\"unavailable\"}}\n\n", "event: error\n",
            "data: invalid\n\n", TEXT})
    void explicitFaultAfterFinishWinsOverSuccess(String lateFault) {
        try (var stream = stream(TEXT + finish("stop") + TRAILER + lateFault + DONE)) {
            stream.next();
            stream.next();
            stream.next();
            assertThat(stream.result()).isNotNull();
            assertThatExceptionOfType(UpstreamException.class).isThrownBy(stream::next);
            assertThat(stream.isWhole()).isFalse();
            assertThat(stream.result()).isNull();
        }
    }

    @Test
    void cancelDrainsBothValidatedAndLocallyBufferedText() {
        try (var stream = stream(TEXT + TEXT + finish("stop") + TRAILER + DONE)) {
            stream.waitForFirstWord();
            stream.interruptRead();
            assertThat(stream.next().text()).isEqualTo("hello");
            assertThat(stream.next().text()).isEqualTo("hello");
            assertThat(stream.next().text()).isEmpty();
            assertThat(stream.next().text()).isEmpty();
            assertThat(stream.next()).isNull();
            assertThat(stream.readCancelled()).isTrue();
            assertThat(stream.reported()).isNotNull();
            assertThat(stream.result()).isNull();
        }
    }

    @Test
    void onlyUsageWithPositiveCompletionCountCannotBeBilledAsAnAnswer() {
        try (var stream = stream(TRAILER + DONE)) {
            assertThatExceptionOfType(UpstreamException.class).isThrownBy(stream::waitForFirstWord)
                    .satisfies(e -> assertThat(e.getKind()).isEqualTo(Kind.BAD_RESPONSE));
            assertThat(stream.result()).isNull();
        }
    }

    @Test
    void cancellingSingleFrameKeepsTextAndReceiptButNotNormalSuccess() {
        String single = "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"},\"finish_reason\":\"stop\"}]," + USAGE + "}\n\n";
        try (var stream = stream(single + DONE)) {
            stream.waitForFirstWord();
            stream.interruptRead();
            assertThat(stream.next().text()).isEqualTo("hi");
            assertThat(stream.next()).isNull();
            assertThat(stream.readCancelled()).isTrue();
            assertThat(stream.reported()).isNotNull();
            assertThat(stream.result()).isNull();
        }
    }

    @Test
    void limitsApplyToPrefaceAndTrailer() {
        String frames = TRAILER.repeat(UpstreamStream.MAX_BUFFERED_FRAMES + 1);
        try (var stream = stream(frames + TEXT)) {
            assertThatExceptionOfType(UpstreamException.class).isThrownBy(stream::waitForFirstWord)
                    .satisfies(e -> assertThat(e.getKind()).isEqualTo(Kind.BAD_RESPONSE));
        }
        try (var stream = stream(TEXT + finish("stop") + frames + DONE)) {
            assertThatExceptionOfType(UpstreamException.class).isThrownBy(() -> {
                while (stream.next() != null) { }
            }).satisfies(e -> assertThat(e.getKind()).isEqualTo(Kind.BAD_RESPONSE));
            assertThat(stream.isWhole()).isFalse();
        }
    }

    @Test
    void boundsAnUnterminatedSseLine() {
        try (var stream = stream(":" + "x".repeat(UpstreamStream.MAX_LINE_CHARS))) {
            assertThatExceptionOfType(UpstreamException.class).isThrownBy(stream::next)
                    .satisfies(e -> assertThat(e.getKind()).isEqualTo(Kind.BAD_RESPONSE));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"error\":{\"message\":\"failed\"}", "\"choices\":[]", "\"choices\":[{}]",
            "\"choices\":[{\"message\":{\"content\":\"partial\"},\"finish_reason\":\"aborted\"}]"})
    void nonStreamingUsageAloneIsNotAnAnswer(String fields) {
        var json = JSON.readTree("{" + fields + "," + USAGE + "}");
        assertThat(Usage.in(json)).isNotNull();
        assertThatExceptionOfType(UpstreamException.class).isThrownBy(() -> ChatPayload.read(json, "test", false));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"finish_reason\":null", ",\"finish_reason\":\"\""})
    void onlyStreamingChunksMayOmitTheFinishReason(String suffix) {
        var json = JSON.readTree("{\"choices\":[{\"message\":{\"content\":\"partial\"}" + suffix + "}]," + USAGE + "}");
        assertThatExceptionOfType(UpstreamException.class).isThrownBy(() -> ChatPayload.read(json, "fixture", false))
                .satisfies(e -> assertThat(e.getKind()).isEqualTo(Kind.BAD_RESPONSE));

        String chunk = "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}" + suffix + "}]}\n\n";
        try (var stream = stream(chunk + finish("stop") + TRAILER + DONE)) {
            assertThat(stream.next().text()).isEqualTo("partial");
            assertThat(stream.isWhole()).isFalse();
            while (stream.next() != null) { }
            assertThat(stream.result().completionTokens()).isEqualTo(1);
        }
    }

    @Test
    void fullResponseLimitAcceptsBoundaryAndRejectsOverflow() {
        var provider = new UpstreamProvider();
        var data = "abcd".getBytes(StandardCharsets.UTF_8);
        assertThat(OpenAiCompatibleClient.readBodyBeforeDeadline(new ByteArrayInputStream(data),
                System.nanoTime() + TIMEOUT, provider, 4)).isEqualTo("abcd");
        assertThatExceptionOfType(UpstreamException.class).isThrownBy(() ->
                OpenAiCompatibleClient.readBodyBeforeDeadline(new ByteArrayInputStream(data),
                        System.nanoTime() + TIMEOUT, provider, 3))
                .satisfies(e -> assertThat(e.getKind()).isEqualTo(Kind.BAD_RESPONSE));
    }

    @Test
    void retryAfterAcceptsSecondsOrAnHttpDateAndIgnoresInvalidValues() {
        Instant now = Instant.parse("2026-12-25T15:00:00Z");
        assertThat(OpenAiCompatibleClient.retrySeconds(" 123 ", now)).isEqualTo(123);
        assertThat(OpenAiCompatibleClient.retrySeconds("Fri, 25 Dec 2026 15:00:35 GMT", now)).isEqualTo(35);
        assertThat(OpenAiCompatibleClient.retrySeconds("-12", now)).isNull();
        assertThat(OpenAiCompatibleClient.retrySeconds("later", now)).isNull();
    }
}
