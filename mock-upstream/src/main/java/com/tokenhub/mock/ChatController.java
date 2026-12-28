package com.tokenhub.mock;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

/**
 * OpenAI-compatible endpoints with deterministic usage and fault switches.
 *
 * Fault switches live in the "model" field so the gateway can reach them through an ordinary route:
 *   mock-small         normal answer
 *   mock-500           HTTP 500 with an OpenAI-shaped error
 *   mock-429           HTTP 429 with Retry-After: 20 (the gateway should cool this provider down)
 *   mock-401           HTTP 401, as if the gateway's provider key were revoked (the gateway should disable it)
 *   mock-400           HTTP 400, the request itself is wrong (the gateway must not try another provider)
 *   mock-slow          thinks for 3 s, then answers normally (for concurrency limits)
 *   mock-timeout       sleeps 130 s, then answers normally (longer than the gateway's deadline)
 *   mock-headers-only  sends the response headers, then never sends a body (for the deadline watchdog)
 *
 * All of them do the same to a request with "stream": true, whose answer comes word by word (StreamingAnswer).
 * These only make a difference for a stream, otherwise they answer normally:
 *   mock-cut           half of the words, then the connection drops
 *   mock-stall         half of the words, then silence until the caller hangs up
 *   mock-mute          "I am the assistant", then the connection drops: not a single word
 *   mock-error         half of the words, then an error object instead of the rest
 *   mock-nousage       the whole answer, but the usage is never reported
 *   mock-openai        the whole answer the way OpenAI sends it: usage in a piece of its own, and only if asked for
 *
 * Usage is a pure function of the input, so tests can assert exact amounts:
 *   prompt_tokens     = ceil(UTF-8 bytes of all message contents / 4)
 *   completion_tokens = local sample length or 20 + (hash(contents) mod 201), capped by max_tokens
 */
@RestController
public class ChatController {

    static final long SLOW_MILLIS = 130_000;

    private final TruthLedger ledger;
    private final StreamingAnswer streamingAnswer;

    public ChatController(TruthLedger ledger, StreamingAnswer streamingAnswer) {
        this.ledger = ledger;
        this.streamingAnswer = streamingAnswer;
    }

    @GetMapping("/v1/models")
    public Map<String, Object> models() {
        return Map.of("object", "list", "data", List.of(
                model(LocalSample.GLM), model(LocalSample.QWEN), model(LocalSample.SPARK),
                model("mock-small"), model("mock-500"), model("mock-429"), model("mock-401"), model("mock-400"),
                model("mock-timeout"), model("mock-headers-only"),
                model("mock-cut"), model("mock-stall"), model("mock-mute"), model("mock-error"), model("mock-nousage"), model("mock-openai")));
    }

    @PostMapping(value = "/v1/chat/completions", produces = {MediaType.APPLICATION_JSON_VALUE, MediaType.TEXT_EVENT_STREAM_VALUE})
    @SuppressWarnings("unchecked")
    public ResponseEntity<?> chat(@RequestBody Map<String, Object> body,
                                  @RequestHeader(value = "X-Request-Id", required = false) String requestId,
                                  @RequestHeader(value = "X-TokenHub-Attempt", required = false) String attemptId,
                                  HttpServletRequest httpRequest, HttpServletResponse httpResponse) throws IOException, InterruptedException {
        String model = String.valueOf(body.getOrDefault("model", "mock-small"));
        List<Map<String, Object>> messages = (List<Map<String, Object>>) body.getOrDefault("messages", List.of());
        String contents = messages.stream().map(m -> String.valueOf(m.get("content"))).collect(Collectors.joining("\n"));
        Integer maxTokens = body.get("max_tokens") instanceof Number n ? n.intValue() : null;

        switch (model) {
            case "mock-500" -> {
                return error(HttpStatus.INTERNAL_SERVER_ERROR, "mock-upstream: injected failure", "server_error");
            }
            case "mock-429" -> {
                return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", "20")
                        .contentType(MediaType.APPLICATION_JSON).body(errorBody("mock-upstream: rate limited", "rate_limit_error"));
            }
            case "mock-401" -> {
                return error(HttpStatus.UNAUTHORIZED, "mock-upstream: invalid api key", "authentication_error");
            }
            case "mock-400" -> {
                return error(HttpStatus.BAD_REQUEST, "mock-upstream: this request is invalid", "invalid_request_error");
            }
            default -> { }
        }

        int promptTokens = Math.ceilDiv(contents.getBytes(StandardCharsets.UTF_8).length, 4);
        List<String> sample = LocalSample.answer(model, messages);
        int natural = sample.isEmpty() ? 20 + Math.floorMod(contents.hashCode(), 201) : sample.size();
        int completionTokens = maxTokens == null ? natural : Math.min(natural, Math.max(maxTokens, 0));
        String finish = completionTokens < natural ? "length" : "stop";

        if (Boolean.TRUE.equals(body.get("stream"))) {
            boolean includeUsage = body.get("stream_options") instanceof Map<?, ?> o && Boolean.TRUE.equals(o.get("include_usage"));
            streamingAnswer.send(model, sample, promptTokens, completionTokens, finish, includeUsage, httpRequest, httpResponse);
            return null;                                          // everything has been written already
        }

        switch (model) {
            case "mock-slow" -> Thread.sleep(3_000);
            case "mock-timeout" -> Thread.sleep(SLOW_MILLIS);
            case "mock-headers-only" -> {
                httpResponse.setContentType(MediaType.APPLICATION_JSON_VALUE);
                httpResponse.flushBuffer();                       // the headers go out, the body never follows
                Thread.sleep(SLOW_MILLIS);
                return null;
            }
            default -> { }
        }
        ledger.record(requestId, attemptId, model, promptTokens, completionTokens, false, "finished");

        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", sample.isEmpty()
                ? "mock reply of " + completionTokens + " tokens to: " + contents.substring(0, Math.min(40, contents.length()))
                : String.join("", sample.subList(0, completionTokens)));
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("message", message);
        choice.put("finish_reason", finish);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("id", "chatcmpl-mock-" + Long.toString(ThreadLocalRandom.current().nextLong(1L << 40), 36));
        response.put("object", "chat.completion");
        response.put("created", Instant.now().getEpochSecond());
        response.put("model", model);
        response.put("choices", List.of(choice));
        response.put("usage", usage(promptTokens, completionTokens));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(response);
    }

    @GetMapping("/truth")
    public List<TruthLedger.Entry> truth() {
        return ledger.all();
    }

    @GetMapping("/truth/count")
    public Map<String, Integer> truthCount() {
        return Map.of("count", ledger.count());
    }

    @DeleteMapping("/truth")
    public Map<String, String> clearTruth() {
        ledger.clear();
        return Map.of("status", "cleared");
    }

    private static Map<String, Object> model(String id) {
        return Map.of("id", id, "object", "model", "owned_by", "mock-upstream");
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, String message, String type) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(errorBody(message, type));
    }

    static Map<String, Object> usage(int promptTokens, int completionTokens) {
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("prompt_tokens", promptTokens);
        usage.put("completion_tokens", completionTokens);
        usage.put("total_tokens", promptTokens + completionTokens);
        return usage;
    }

    static Map<String, Object> errorBody(String message, String type) {
        return Map.of("error", Map.of("message", message, "type", type, "code", type));
    }
}
