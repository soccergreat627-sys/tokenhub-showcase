package com.tokenhub.support;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * 测试里的成员：真的走网络，问一次流式，一段一段地收。
 * 收到一半就 close，连接真的会断，等于他关掉了页面。MockMvc 没有网络，演不出这个。
 */
public final class StreamingChat implements AutoCloseable {

    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpResponse<InputStream> response;
    private final BufferedReader lines;
    private final List<String> events = new ArrayList<>();
    private final StringBuilder text = new StringBuilder();
    private int words;
    private String finishReason;
    private String answeredBy;
    private JsonNode error;

    private StreamingChat(HttpResponse<InputStream> response) {
        this.response = response;
        this.lines = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
    }

    /** 发请求，等到响应头就回来，正文还一个字没收。idempotencyKey 可以是 null。 */
    public static StreamingChat open(String baseUrl, String key, String idempotencyKey, String body) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + "/chat/completions"))
                .header("Authorization", "Bearer " + key)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")                    // 就算这么写，开口之前的错误也得是 JSON
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        return new StreamingChat(HTTP.send(request.build(), HttpResponse.BodyHandlers.ofInputStream()));
    }

    public int status() {
        return response.statusCode();
    }

    public String header(String name) {
        return response.headers().firstValue(name).orElse(null);
    }

    /** 开口之前就失败的，正文不是流，是一个普通的 JSON。 */
    public JsonNode json() throws IOException {
        return JSON.readTree(response.body().readAllBytes());
    }

    /** 收下一段，返回 data: 后面的原文。回答结束了就是 null。一段以一个空行结尾，空行到了才算收到，SDK 也是这么认的。 */
    public String next() throws IOException {
        String line;
        while ((line = lines.readLine()) != null) {
            if (line.startsWith("data:")) {
                if (!"".equals(lines.readLine())) {
                    throw new IOException("no blank line after: " + line);
                }
                String data = line.substring("data:".length()).strip();
                events.add(data);
                if (!data.equals("[DONE]")) {
                    remember(JSON.readTree(data));
                }
                return data;
            }
        }
        return null;
    }

    private void remember(JsonNode piece) {
        JsonNode choice = piece.path("choices").path(0);
        String said = choice.path("delta").path("content").asString("");
        text.append(said);
        if (!said.isEmpty() || !choice.path("delta").path("reasoning_content").asString("").isEmpty()) {
            words++;
        }
        finishReason = choice.path("finish_reason").asString(finishReason);
        answeredBy = piece.path("model").asString(answeredBy);
        error = piece.has("error") ? piece.path("error") : error;
    }

    /** 一直收，收到够了为止。还没够流就结束了，返回 false。 */
    public boolean readUntil(BooleanSupplier enough) throws IOException {
        while (!enough.getAsBoolean()) {
            if (next() == null) {
                return false;
            }
        }
        return true;
    }

    public boolean readWords(int n) throws IOException {
        return readUntil(() -> words >= n);
    }

    public void readAll() throws IOException {
        readUntil(() -> false);
    }

    /** 到现在为止收到的每一段，data: 后面的原文。 */
    public List<String> events() {
        return events;
    }

    /** 收到的字连起来。 */
    public String text() {
        return text.toString();
    }

    /** 收到了几段有字的，思考过程也算。 */
    public int words() {
        return words;
    }

    /** 模型说的"说完了"，还没说就是 null。 */
    public String finishReason() {
        return finishReason;
    }

    /** 每一段里写着的 model：是哪个上游模型答的。 */
    public String answeredBy() {
        return answeredBy;
    }

    /** 最后一段是不是 [DONE]。 */
    public boolean done() {
        return !events.isEmpty() && events.getLast().equals("[DONE]");
    }

    /** 说到一半断了，网关补的那段错误。没有就是 null。 */
    public JsonNode error() {
        return error;
    }

    /** 走人：正文还没收完就关，JDK 的客户端会断开连接。 */
    @Override
    public void close() throws IOException {
        response.body().close();
    }
}
