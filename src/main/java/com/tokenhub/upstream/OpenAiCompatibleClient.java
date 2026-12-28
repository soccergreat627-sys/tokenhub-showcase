package com.tokenhub.upstream;

import com.tokenhub.billing.ProviderMetering;
import com.tokenhub.entity.UpstreamProvider;
import com.tokenhub.upstream.UpstreamException.Kind;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 用 OpenAI 协议调一个上游。只管发请求、收响应、分类失败；不碰数据库、不在事务里。
 *
 * 超时分两段管：JDK HttpClient 的 timeout 只管到"收到响应头"（docs/notes/技术验证.md 第 1 条实测过），
 * 读正文那一段由自己的看门狗管（Watchdog）：到截止时间还没读完，就从另一根线程把流关掉。
 * 截止时间由外面传进来：换了几家上游，也共用同一个总时限。
 */
@Component
public class OpenAiCompatibleClient {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration ERROR_BODY_WAIT = Duration.ofSeconds(5);
    private static final int RESPONSE_BYTES = 8 * 1024 * 1024;
    private static final int ERROR_BYTES = 16 * 1024;

    /** 用 HTTP/1.1，一个请求占一条连接。HTTP/2 是大家挤一条：它一断全断，而且 DeepSeek 最多让同时跑 128 个，再多就报错。 */
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(CONNECT_TIMEOUT).build();
    private final ObjectMapper mapper;
    private final ProviderMetering metering;
    private final com.tokenhub.stream.StreamStops stops;
    private final com.tokenhub.service.ProviderSecrets secrets;
    private final long idleNanos;                                         // 流式：多久没动静就掐断

    public OpenAiCompatibleClient(ObjectMapper mapper, @Value("${tokenhub.stream.idle-seconds}") long idleSeconds,
                                  com.tokenhub.service.ProviderSecrets secrets, com.tokenhub.stream.StreamStops stops,
                                  ProviderMetering metering) {
        this.metering = metering;
        this.stops = stops;
        this.secrets=secrets;
        this.mapper = mapper;
        this.idleNanos = Duration.ofSeconds(idleSeconds).toNanos();
    }

    /** 非流式：等整篇回答读完，一次返回。 */
    public UpstreamResult chat(UpstreamProvider provider, String requestId, String attemptId, ObjectNode body, long deadline) {
        HttpResponse<InputStream> response = send(provider, requestId, attemptId, body, deadline, Long.MAX_VALUE);
        return resultIn(readBodyBeforeDeadline(response.body(), deadline, provider, RESPONSE_BYTES), provider);
    }

    /** 流式：等它开口就返回，后面的由调用的人一段一段读。没开口就出错，在这里抛出去，外面还能换一家。 */
    public UpstreamStream openStream(UpstreamProvider provider, String requestId, String attemptId, ObjectNode body, long deadline) {
        HttpResponse<InputStream> response = send(provider, requestId, attemptId, body, deadline, idleNanos);
        UpstreamStream stream = new UpstreamStream(response.body(), provider.getName(), deadline, idleNanos, mapper,
                GlmStreamRisk.applies(provider.getBaseUrl()));
        try {
            metering.forModel(body.path("model").asString(""))
                    .auditRequestId(response.headers()).ifPresent(stream::useAuditId);
            stops.attach(requestId, stream::interruptRead);
            stream.waitForFirstWord();
            return stream;
        } catch (RuntimeException e) {
            stream.close();
            throw e;
        }
    }

    boolean stopped(String rid) {
        return stops.stopped(rid);
    }

    /** Before the first response byte, cancel the JDK exchange, not the servlet or its JDBC operations. */
    private HttpResponse<InputStream> waitForHeaders(String rid, HttpRequest request) throws IOException, InterruptedException {
        if (stops.stopped(rid)) throw new IOException("stopped before sending");
        var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        stops.attach(rid, () -> pending.cancel(true));
        try {
            var response = pending.get();
            stops.attach(rid, () -> Watchdog.closeQuietly(response.body()));
            return response;
        } catch (java.util.concurrent.CancellationException cancelled) {
            throw new IOException("stream cancelled", cancelled);
        } catch (java.util.concurrent.ExecutionException failure) {
            if (failure.getCause() instanceof IOException io) throw io;
            throw new IOException("upstream request failed", failure.getCause());
        } catch (InterruptedException interrupted) {
            pending.cancel(true);
            throw interrupted;
        }
    }

    /** 发请求，等响应头。回来的一定是 2xx，正文还没读；别的情况都抛出去。patience 是最多肯等多久。 */
    private HttpResponse<InputStream> send(UpstreamProvider provider, String requestId, String attemptId, ObjectNode body, long deadline, long patience) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            // The prepared attempt never reached HttpClient. Its supplier cost is known to be zero.
            throw new UpstreamException(Kind.LOCAL_TIMEOUT, "no time left to call " + provider.getName(), null);
        }
        HttpRequest request = buildRequest(provider, requestId, attemptId, body, Math.min(remaining, patience));

        HttpResponse<InputStream> response;                               // 响应头一到就返回，正文我们自己读
        try {
            response = patience == Long.MAX_VALUE
                    ? http.send(request, HttpResponse.BodyHandlers.ofInputStream())
                    : waitForHeaders(requestId, request);
        } catch (HttpConnectTimeoutException | ConnectException e) {
            throw new UpstreamException(Kind.UNREACHABLE, "cannot connect to " + provider.getName(), e);
        } catch (HttpTimeoutException e) {
            throw new UpstreamException(patience < remaining ? Kind.STALLED : Kind.TIMEOUT, provider.getName() + " did not answer in time", e);
        } catch (IOException e) {
            throw new UpstreamException(Kind.BROKEN, "connection to " + provider.getName() + " broke before it answered", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UpstreamException(Kind.BROKEN, "interrupted while calling " + provider.getName(), e);
        }

        if (response.statusCode() / 100 != 2) {
            JsonNode error = errorIn(response.body(), provider, Math.min(deadline, System.nanoTime() + ERROR_BODY_WAIT.toNanos()));
            if (ChatPayload.filtered(error)) {
                throw UpstreamException.filtered(provider.getName(), response.statusCode());
            }
            String reason = error != null && error.path("message").isString() ? error.path("message").asString() : null;
            if (reason != null && reason.isBlank()) reason = null;
            String auth = request.headers().firstValue("Authorization").orElse("");
            if (reason != null && auth.startsWith("Bearer ") && auth.length() > 7) {
                reason = reason.replace(auth.substring(7), "[redacted]");
            }
            if (reason != null && reason.length() > 300) reason = reason.substring(0, 300);
            throw UpstreamException.badStatus(provider.getName(), response.statusCode(), reason,
                    response.headers().firstValue("Retry-After").map(value -> retrySeconds(value, Instant.now())).orElse(null));
        }
        return response;
    }

    /** 智谱按调用号关联账单。重试复用原请求体，不能把渠道专属字段带到下一家。 */
    static ObjectNode bodyForAttempt(String baseUrl, String attemptId, ObjectNode body) {
        // Appending "/chat/completions" requires the exact API path without a trailing slash.
        // Keep the outbound id allowlist narrower than the cost / inbound usage safeguard.
        if (baseUrl == null || !baseUrl.matches("(?i:https://open[.]bigmodel[.]cn)(?::443)?/api/paas/v4")) return body;
        ObjectNode request = body.deepCopy().put("request_id", attemptId);
        if (request.path("stream").asBoolean(false)) {
            request.putObject("stream_options").put("include_usage", true).put("chunk_include_usage", true);
        }
        return request;
    }

    private HttpRequest buildRequest(UpstreamProvider provider, String requestId, String attemptId, ObjectNode body, long patience) {
        try {
            ObjectNode payload = bodyForAttempt(provider.getBaseUrl(), attemptId, body);
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(provider.getBaseUrl() + "/chat/completions"))
                    .timeout(Duration.ofNanos(patience))                  // 这个只管到响应头
                    .header("Content-Type", "application/json")
                    .header("X-Request-Id", requestId)
                    .header("X-TokenHub-Attempt", attemptId)
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload), StandardCharsets.UTF_8));
            if (!com.tokenhub.config.DemoMode.simulated(provider.getBaseUrl())
                    && provider.getApiKey() != null && !provider.getApiKey().isBlank()) {
                builder.header("Authorization", "Bearer " + secrets.open(provider.getApiKey()));
            }
            return builder.build();
        } catch (IllegalArgumentException | IllegalStateException | IndexOutOfBoundsException e) {
            // 地址或者钥匙填错了，请求根本发不出去。不把 e 带上：它的消息里可能有钥匙的明文，会跟着进日志
            throw new UpstreamException(Kind.UNREACHABLE, "the address or key of " + provider.getName() + " is not usable", null);
        }
    }

    /** 上游回了 200，不等于答案能用：正文得是 JSON，还得有用量。不能用就当它没答好，由外面换下一家。 */
    private UpstreamResult resultIn(String text, UpstreamProvider provider) {
        JsonNode json;
        try {
            json = mapper.readTree(text);
        } catch (JacksonException e) {
            throw new UpstreamException(Kind.BAD_RESPONSE, provider.getName() + " answered with something that is not JSON", e);
        }
        boolean spoke = !ChatPayload.read(json, provider.getName(), false).text().isEmpty();
        Usage usage = Usage.in(json);
        if (usage == null || spoke != (usage.completionTokens() > 0)) {
            throw new UpstreamException(Kind.BAD_RESPONSE, provider.getName() + " answered without consistent usage", null);
        }
        return new UpstreamResult(json, usage.promptTokens(), usage.completionTokens(), json.path("id").asString(null));
    }

    /** 把正文一次读完。读之前把看门狗放出去，到截止时间还没读完，它就把流关掉。 */
    static String readBodyBeforeDeadline(InputStream in, long deadlineNanos, UpstreamProvider provider, int byteLimit) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
            Watchdog.closeQuietly(in);
            throw new UpstreamException(Kind.TIMEOUT, provider.getName() + " deadline passed before the body arrived", null);
        }
        AtomicBoolean fired = new AtomicBoolean(false);
        ScheduledFuture<?> timer = Watchdog.after(remaining, () -> {
            fired.set(true);
            Watchdog.closeQuietly(in);
        });
        try (in) {
            byte[] bytes = in.readNBytes(byteLimit + 1);
            if (fired.get() || deadlineNanos - System.nanoTime() <= 0) {
                throw new UpstreamException(Kind.TIMEOUT, provider.getName() + " timed out reading the body", null);
            }
            if (bytes.length > byteLimit) {
                throw new UpstreamException(Kind.BAD_RESPONSE, provider.getName() + " exceeded the response size limit", null);
            }
            return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new UpstreamException(Kind.BAD_RESPONSE, provider.getName() + " sent invalid UTF-8", e);
        } catch (IOException e) {
            if (fired.get()) {
                throw new UpstreamException(Kind.TIMEOUT, provider.getName() + " stalled while sending the body", e);
            }
            throw new UpstreamException(Kind.BROKEN, "connection to " + provider.getName() + " broke while reading the body", e);
        } finally {
            timer.cancel(false);
        }
    }

    /** 只接受受限的 JSON 错误消息。避免把整页 HTML、代理诊断或请求原文带回客户端。 */
    private JsonNode errorIn(InputStream in, UpstreamProvider provider, long deadline) {
        try {
            String text = readBodyBeforeDeadline(in, deadline, provider, ERROR_BYTES);
            return mapper.readTree(text).path("error");
        } catch (UpstreamException | JacksonException unreadable) {
            return null;
        }
    }

    /** RFC 9110 §10.2.3，支持非负秒数和标准 HTTP 日期。实际冷却时长由 ProviderCooldown 封顶。 */
    static Integer retrySeconds(String value, Instant now) {
        String trimmed = value.strip();
        try {
            if (trimmed.matches("[0-9]+")) return Math.toIntExact(Math.min(Integer.MAX_VALUE, Long.parseLong(trimmed)));
            Instant at = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return Math.clamp(at.getEpochSecond() - now.getEpochSecond(), 0, Integer.MAX_VALUE);
        } catch (DateTimeParseException | NumberFormatException e) {
            return null;
        }
    }
}
