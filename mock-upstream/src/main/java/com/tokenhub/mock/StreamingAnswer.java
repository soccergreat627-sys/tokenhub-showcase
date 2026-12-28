package com.tokenhub.mock;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Sends an answer word by word, in the shape recorded from DeepSeek on 2026-12-22:
 *   data: {.., "choices":[{"index":0,"delta":{"role":"assistant","content":""},"finish_reason":null}], "usage":null}
 *   data: {.., "choices":[{"index":0,"delta":{"content":"a word"},"finish_reason":null}], "usage":null}      one per completion token
 *   data: {.., "choices":[{"index":0,"delta":{"content":""},"finish_reason":"stop"}], "usage":{..}}
 *   data: [DONE]
 * "usage":null is there only if stream_options.include_usage was asked for; the real usage comes either way.
 *
 * Everything is written on the request thread. What goes wrong depends on the model, see ChatController.
 */
@Component
public class StreamingAnswer {

    private static final long PACE_MILLIS = 25;
    private static final long NEVER = Long.MAX_VALUE;

    /** 221 pieces, one more than the longest answer has. */
    private static final String[] WORDS = """
            这是|模拟|上游|的|回答|，|不是|真的|模型|写|的|。|它|一个|词|一个|词|地|发|出来|，|每|一段|正好|算|一个| token|，|\
            所以|你|能|看见|字|是|怎么|蹦|出来|的|。|\n\n|\
            真的|模型|也是|这么|写|的|：|每次|只|想出|下一个|词|，|写完|一个|，|再|想|下一个|。|服务器|不|等|整篇|写完|，|\
            写出|一个|就|先|发|一个|，|这|就叫|流式|，|英文|是| streaming|。|第一个|字|很快|就|到|，|后面|的|一边|写|一边|读|，|不用|干等|。|\n\n|\
            难|的|地方|在|算账|。|字|是|一边|写|一边|发|出去|的|，|用量|却|要|等|最后|一段|才|报|。|\
            要是|半路|断了|，|那一段|就|永远|收不到|，|可是|字|已经|给|出去|了|。|\n\n|\
            TokenHub| 的|办法|很|简单|：|说完了|，|按|上游|报|的|用量|收|；|上游|异常|中断|，|整单|免费|；|\
            没有|用量|或|主动|停止|，|输入|免费|，|输出|按|保守|估算|计费|。|\n\n|\
            所以|网关|一边|转发|，|一边|数|自己|发|了|几段|，|每|两秒|往|数据库|里|记|一次|。|\
            这样|一来|，|就算|它|自己|半路|死了|，|重新|启动|以后|也|能|核对|进度|，|没有|完整|用量|就|释放|预留|。""".split("\\|");

    private final TruthLedger ledger;
    private final JsonMapper json;

    public StreamingAnswer(TruthLedger ledger, JsonMapper json) {
        this.ledger = ledger;
        this.json = json;
    }

    /** Returns when the stream is over, whichever way it ended. */
    public void send(String model, List<String> sample, int promptTokens, int completionTokens, String finish, boolean includeUsage,
                     HttpServletRequest request, HttpServletResponse response) throws IOException, InterruptedException {
        // The pieces of one answer are all alike, only "choices" changes, and "usage" at the very end.
        Map<String, Object> piece = new LinkedHashMap<>();
        piece.put("id", "chatcmpl-mock-" + Long.toString(ThreadLocalRandom.current().nextLong(1L << 40), 36));
        piece.put("object", "chat.completion.chunk");
        piece.put("created", Instant.now().getEpochSecond());
        piece.put("model", model);
        piece.put("choices", choices("assistant", "", null));
        if (includeUsage && !model.equals("mock-nousage")) {
            piece.put("usage", null);
        }

        int planned = switch (model) {
            case "mock-mute" -> 0;
            case "mock-cut", "mock-stall", "mock-error" -> Math.ceilDiv(completionTokens, 2);
            default -> completionTokens;
        };
        String ending = switch (model) {
            case "mock-cut", "mock-mute" -> "cut";
            case "mock-error" -> "error";
            default -> "finished";
        };
        long clock = System.currentTimeMillis() + switch (model) {
            case "mock-slow" -> 3_000;
            case "mock-timeout" -> ChatController.SLOW_MILLIS;
            default -> 0;
        };

        int sent = 0;                                             // words that really went out
        try {
            waitUntil(clock, request);
            response.setContentType("text/event-stream;charset=UTF-8");
            response.flushBuffer();                               // the headers go first
            if (model.equals("mock-headers-only")) {
                waitUntil(NEVER, request);
            }
            write(response, json.writeValueAsString(piece));
            while (sent < planned) {
                clock += sample.isEmpty() ? PACE_MILLIS : 85;
                waitUntil(clock, request);
                boolean theEnd = sent + 1 == completionTokens && finish.equals("stop");
                String word = sample.isEmpty() ? (theEnd ? "（完）" : WORDS[sent % WORDS.length]) : sample.get(sent);
                piece.put("choices", choices(null, word, null));
                write(response, json.writeValueAsString(piece));
                sent++;
            }
            if (model.equals("mock-stall")) {
                waitUntil(NEVER, request);
            }
        } catch (IOException e) {
            ending = "hung_up";                                   // the other side closed the connection: stop generating
        }

        // Recorded before the caller can see the end: whoever has seen it finds the entry.
        ledger.record(request.getHeader("X-Request-Id"), request.getHeader("X-TokenHub-Attempt"), model, promptTokens, sent, true, ending);

        switch (ending) {
            case "cut" -> CallerConnection.drop(request);
            case "error" -> write(response, json.writeValueAsString(
                    ChatController.errorBody("mock-upstream: injected failure in the middle of the answer", "server_error")));
            case "finished" -> {
                Map<String, Object> usage = ChatController.usage(promptTokens, completionTokens);
                piece.put("choices", choices(null, "", finish));
                if (!model.equals("mock-nousage") && !model.equals("mock-openai")) {
                    piece.put("usage", usage);
                }
                write(response, json.writeValueAsString(piece));
                if (model.equals("mock-openai") && includeUsage) {   // OpenAI reports it in a piece of its own
                    piece.put("choices", List.of());
                    piece.put("usage", usage);
                    write(response, json.writeValueAsString(piece));
                }
                write(response, "[DONE]");
            }
            default -> { }                                        // hung_up: nobody is listening any more
        }
    }

    private static List<Map<String, Object>> choices(String role, String content, String finish) {
        Map<String, Object> delta = new LinkedHashMap<>();
        if (role != null) {
            delta.put("role", role);
        }
        delta.put("content", content);
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", finish);
        return List.of(choice);
    }

    /** One piece: a "data:" line and the empty line that ends it, sent off at once. */
    private static void write(HttpServletResponse response, String data) throws IOException {
        response.getOutputStream().write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        response.flushBuffer();
    }

    /** Waits until this moment, and looks every 25 ms whether the other side is still there. */
    private static void waitUntil(long clock, HttpServletRequest request) throws IOException, InterruptedException {
        do {
            Thread.sleep(Math.clamp(clock - System.currentTimeMillis(), 0, PACE_MILLIS));
            if (CallerConnection.hungUp(request)) {
                throw new IOException("the caller hung up");
            }
        } while (System.currentTimeMillis() < clock);
    }
}
