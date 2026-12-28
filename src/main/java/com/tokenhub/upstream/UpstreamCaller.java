package com.tokenhub.upstream;

import com.tokenhub.entity.UpstreamAttempt;
import com.tokenhub.redis.ProviderCooldown;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;

/** 换上游就在这里：一家一家试，成功就返回，换不了或者都试完了就把失败抛出去。非流式和流式共用这一个循环。 */
@Slf4j
@Component
public class UpstreamCaller {

    private final RouteSelector routeSelector;
    private final AttemptRecorder recorder;
    private final OpenAiCompatibleClient client;
    private final ProviderCooldown cooldown;
    private final Duration totalTimeout;
    private final Duration streamTimeout;
    private final SparkPolicy spark;

    public UpstreamCaller(RouteSelector routeSelector, AttemptRecorder recorder, OpenAiCompatibleClient client, ProviderCooldown cooldown,
                          @Value("${tokenhub.upstream.request-timeout-seconds}") long timeoutSeconds,
                          @Value("${tokenhub.stream.max-seconds}") long streamSeconds, SparkPolicy spark) {
        this.spark = spark;
        this.routeSelector = routeSelector;
        this.recorder = recorder;
        this.client = client;
        this.cooldown = cooldown;
        this.totalTimeout = Duration.ofSeconds(timeoutSeconds);
        this.streamTimeout = Duration.ofSeconds(streamSeconds);
    }

    /** 开口了的那一家：流、调的是谁、这次调用的记录。 */
    public record Opened(UpstreamStream stream, RouteSelector.Selected selected, UpstreamAttempt attempt) {}

    /** "试一家"这一步。两种请求只有这一步不一样。 */
    private interface OneTry<T> {
        T run(RouteSelector.Selected selected, UpstreamAttempt attempt, long deadline, ObjectNode outgoing);
    }

    /** 非流式：整篇回答拿到手，才算成功。 */
    public record Answer(UpstreamAttempt attempt,RouteSelector.Selected selected,UpstreamResult result) {}

    public Answer call(String requestId, Long modelId, ObjectNode body) {
        return tryEach(requestId, modelId, body, totalTimeout, false, (selected, attempt, deadline, outgoing) -> {
            UpstreamResult result = client.chat(selected.provider(), requestId, attempt.getAttemptId(), outgoing, deadline);
            cooldown.succeeded(selected.provider().getId());
            return new Answer(attempt,selected,result);
        });
    }

    /** 流式：开口了，就算选定这一家。它后来说没说完、收多少钱，由 StreamRelay 收尾。 */
    public Opened open(String requestId, Long modelId, ObjectNode body) {
        return tryEach(requestId, modelId, body, streamTimeout, true, (selected, attempt, deadline, outgoing) -> {
            UpstreamStream stream = client.openStream(selected.provider(), requestId, attempt.getAttemptId(), outgoing, deadline);
            // Capture the first task id before a cancellation discards the supplier's final frame.
            attempt.setProviderResponseId(stream.responseId());
            return new Opened(stream, selected, attempt);
        });
    }

    private <T> T tryEach(String requestId, Long modelId, ObjectNode body, Duration timeout, boolean streaming, OneTry<T> oneTry) {
        long deadline = System.nanoTime() + timeout.toNanos();               // 试几家都共用这一个总时限
        RuntimeException lastFailure = null;
        int attemptNo = 0;

        var candidates = streaming ? routeSelector.candidates(modelId, true) : routeSelector.candidates(modelId);
        for (RouteSelector.Selected selected : candidates) {
            if (Thread.currentThread().isInterrupted()) {
                throw new UpstreamException(UpstreamException.Kind.BROKEN, "interrupted before calling upstream", null);
            }
            if (deadline - System.nanoTime() <= 0) {
                throw new UpstreamException(UpstreamException.Kind.TIMEOUT, "no time left to try another upstream", null);
            }
            body.put("model", selected.route().getUpstreamModel());          // 换成那一家的叫法
            String url = selected.provider().getBaseUrl();
            try (var slot = spark.acquire(url, body, deadline, () -> streaming && client.stopped(requestId))) {
                UpstreamAttempt attempt;
                try {
                    try {
                        attempt = recorder.prepare(requestId, attemptNo + 1, selected);
                    } catch (ProcurementLimits.NeedsPooledBudget emptyLane) {
                        // No HTTP request has been sent. The first transaction has released all locks.
                        attempt = recorder.prepareAcrossLanes(requestId, attemptNo + 1, selected);
                    }
                } catch (ProcurementLimits.Denied declined) {
                    // Its transaction rolled back. Preserve first-attempt semantics for the next route.
                    lastFailure = declined;
                    continue;
                }
                attemptNo++;
                boolean hadTime = deadline - System.nanoTime() > timeout.toNanos() / 2;       // 轮到它的时候，时间还剩一大半
                try {
                    T answer = oneTry.run(selected, attempt, deadline, spark.outgoing(url, body));
                    if (slot != null && answer instanceof Opened opened) slot.transferTo(opened.stream());
                    return answer;
                } catch (UpstreamException e) {
                    boolean unsent = e.getKind() == UpstreamException.Kind.LOCAL_TIMEOUT;
                    if (streaming && client.stopped(requestId)) {
                        if (unsent) recorder.failed(attempt, e);
                        else recorder.stopped(attempt, "CLIENT_STOP");
                        throw com.tokenhub.common.BizException.conflict("CLIENT_STOP", "stopped before first content");
                    }
                    recorder.failed(attempt, e);
                    if (!unsent && (hadTime || e.getKind() != UpstreamException.Kind.TIMEOUT)) {   // 只分到一点剩下的时间，没来得及答完不能怪它
                        cooldown.failed(selected.provider(), e);                 // 坏得多了，让它歇一会儿
                    }
                    log.warn("request {} attempt {} on {} failed: {} {}", requestId, attemptNo, selected.provider().getName(), e.getKind(), e.getMessage());
                    if (!e.isRetryable() || Thread.currentThread().isInterrupted()) {
                        throw e;                                                 // 换谁都没用
                    }
                    lastFailure = e;                                             // 记住，继续下一家
                }
            }
        }
        throw lastFailure;                                                   // 候选都试完了，还是没成
    }
}
