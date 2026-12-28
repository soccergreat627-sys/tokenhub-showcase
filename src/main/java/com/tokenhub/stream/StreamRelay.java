package com.tokenhub.stream;

import com.tokenhub.billing.CostCalculator;
import com.tokenhub.billing.ProviderMetering;
import com.tokenhub.billing.SettlementService;
import com.tokenhub.billing.TokenEstimator;
import com.tokenhub.common.BizException;
import com.tokenhub.entity.ModelPricing;
import com.tokenhub.entity.RequestTicket;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.redis.ProviderCooldown;
import com.tokenhub.upstream.AttemptRecorder;
import com.tokenhub.upstream.UpstreamCaller;
import com.tokenhub.upstream.UpstreamException;
import com.tokenhub.upstream.UpstreamResult;
import com.tokenhub.upstream.UpstreamStream;
import com.tokenhub.upstream.UpstreamStream.Piece;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The subscriber owns the HTTP response. The generator owns the upstream, stop registration and
 * admission.
 */
@Slf4j
@Component
public class StreamRelay {

    private final ExecutorService generators =
            Executors.newThreadPerTaskExecutor(
                    Thread.ofVirtual()
                            .inheritInheritableThreadLocals(false)
                            .name("generate-", 1)
                            .factory());

    @jakarta.annotation.PreDestroy
    void drainGenerators() {
        generators.shutdown();
        try {
            if (!generators.awaitTermination(60, TimeUnit.SECONDS)) generators.shutdownNow();
        } catch (InterruptedException interrupted) {
            generators.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private static final String ALREADY_FINISHED = "ALREADY_FINISHED"; // 单子已经被别人收尾了

    /** 一次流式请求走到哪了。 */
    private static class Progress {
        private final List<Piece> tail = new ArrayList<>(); // 说完以后的几段，先扣着，结完账再发
        private final DeliveryWindow delivery = new DeliveryWindow();
        private boolean sealed;
        private String trouble; // 没说完，或者没报用量，是为什么。null = 一切正常
        private UpstreamException fault; // 要是上游的错，就是它
    }

    private final StreamStops stops;
    private final UpstreamCaller upstreamCaller;
    private final AttemptRecorder recorder;
    private final ProviderCooldown cooldown;
    private final RequestTicketMapper requestTicketMapper;
    private final CostCalculator costCalculator;
    private final SettlementService settlementService;
    private final ObjectMapper mapper;
    private final com.tokenhub.job.GatewayLease lease;
    private final ReplayStore store;
    private final ReplayHints hints;
    private final long checkpointNanos;
    private final com.tokenhub.billing.StopSettlements deferred;
    private final ProviderMetering metering;

    public StreamRelay(
            StreamStops stops,
            UpstreamCaller upstreamCaller,
            AttemptRecorder recorder,
            ProviderCooldown cooldown,
            RequestTicketMapper requestTicketMapper,
            CostCalculator costCalculator,
            SettlementService settlementService,
            ObjectMapper mapper,
            com.tokenhub.job.GatewayLease lease,
            ReplayStore store,
            ReplayHints hints,
            @Value("${tokenhub.stream.checkpoint-millis}") long checkpointMillis,
            com.tokenhub.billing.StopSettlements deferred,
            ProviderMetering metering) {
        this.metering = metering;
        this.deferred = deferred;
        this.stops = stops;
        this.upstreamCaller = upstreamCaller;
        this.recorder = recorder;
        this.cooldown = cooldown;
        this.requestTicketMapper = requestTicketMapper;
        this.costCalculator = costCalculator;
        this.settlementService = settlementService;
        this.mapper = mapper;
        this.lease = lease;
        this.store = store;
        this.hints = hints;
        this.checkpointNanos = Duration.ofMillis(checkpointMillis).toNanos();
    }

    public void relay(
            RequestTicket ticket,
            ModelPricing pricing,
            ObjectNode body,
            boolean showUsage,
            HttpServletResponse response,
            Runnable release) {
        String rid = ticket.getRequestId();
        UpstreamCaller.Opened call = null;
        MemberStream member;
        try {
            int estPrompt = TokenEstimator.prompt(body.path("messages"));
            stops.begin(rid);
            if (ticket.getStopRef() != null && requestTicketMapper.stopRequested(rid))
                throw BizException.conflict("CLIENT_STOP", "stopped before starting");
            call = upstreamCaller.open(rid, ticket.getModelId(), body);
            member =
                    startGeneration(
                            ticket, pricing, body, showUsage, call, rid, estPrompt, release);
        } catch (RuntimeException | Error failure) {
            // No worker took ownership, including when submission failed during shutdown.
            try {
                if (call != null) call.stream().close();
            } finally {
                finishGeneration(rid, release);
            }
            throw failure;
        }
        try {
            member.display(response);
        } catch (IOException | RuntimeException gone) {
            log.debug("detached reader {}", rid);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void finishGeneration(String rid, Runnable release) {
        try {
            stops.remove(rid);
        } finally {
            release.run();
        }
    }

    private MemberStream startGeneration(
            RequestTicket ticket,
            ModelPricing pricing,
            ObjectNode body,
            boolean showUsage,
            UpstreamCaller.Opened call,
            String rid,
            int estPrompt,
            Runnable release) {
        UpstreamStream stream = call.stream();
        Progress progress = new Progress();
        progress.delivery.captureUpTo(
                metering.forModel(call.attempt().getUpstreamModel()).captureLimit());
        MemberStream member = new MemberStream(store, rid, showUsage, progress.delivery);
        List<Piece> first = stream.takeInitialPage();
        if (first.isEmpty()) {
            markFirstContent(rid, estPrompt, call);
        } else {
            try {
                member.start(estPrompt, first);
            } catch (ReplayStore.Closed closed) {
                firstPageClosed(rid, call);
            } catch (RuntimeException failure) {
                recordStop(call, "STORAGE_ERROR", stream.reported());
                throw failure;
            }
        }
        generators.execute(
                () -> {
                    try {
                        try (stream) {
                            pump(rid, call, member, progress);
                        }
                        // A pending wallet write can still succeed in recovery. EOF reconnects by
                        // cursor.
                        if (!settle(ticket, pricing, call, estPrompt, progress, body)) return;
                        if (progress.trouble == null || progress.trouble.startsWith("NO_USAGE"))
                            member.finish();
                        else member.fail(ReplayController.error(mapper, progress.trouble, rid));
                    } catch (RuntimeException e) {
                        log.error(
                                "stream {} delegated to recovery ({})",
                                rid,
                                e.getClass().getSimpleName());
                    } finally {
                        try {
                            finishGeneration(rid, release);
                        } finally {
                            member.close();
                            hints.published(rid);
                        }
                    }
                });
        return member;
    }

    /** 先记，再发：网关要是这时候死了，事后也知道成员可能已经收到东西了。 */
    private void markFirstContent(String rid, int estPrompt, UpstreamCaller.Opened call) {
        if (requestTicketMapper.markFirstContent(rid, estPrompt) != 1) firstPageClosed(rid, call);
    }

    private void firstPageClosed(String rid, UpstreamCaller.Opened call) {
        if (requestTicketMapper.stopRequested(rid)) {
            recordStop(call, "CLIENT_STOP", call.stream().reported());
            throw BizException.conflict("CLIENT_STOP", "stopped before first content");
        }
        recorder.stopped(call.attempt(), ALREADY_FINISHED);
        throw BizException.conflict("REQUEST_ALREADY_FINISHED", "request was already finished");
    }

    /** 一段一段地转，直到说完，或者出了岔子。只记下是怎么停的，不往外抛。 */
    private void pump(String rid, UpstreamCaller.Opened call, MemberStream member, Progress p) {
        UpstreamStream stream = call.stream();
        // A combined text+finish frame still goes through sendFinalText, not member.start.
        // Its first durable delivery must be checkpointed before settlement can block.
        long nextCheckpoint =
                System.nanoTime() + (p.delivery.latest().delivered() == 0 ? 0 : checkpointNanos);
        try {
            for (Piece piece = stream.next(); piece != null; piece = stream.next()) {
                // A suspended JVM might resume after another gateway has taken over.
                if (!lease.active()) {
                    p.trouble = ALREADY_FINISHED;
                    break;
                }
                // Keep the piece already returned by next(). The cancelled transport can
                // yield only complete frames already in the local decoder.
                if (p.trouble == null && stops.stopped(rid)) {
                    p.trouble = "CLIENT_STOP";
                    stream.interruptRead();
                }
                if (stream.isWhole()) {
                    if (piece.text().isEmpty()) {
                        p.tail.add(piece);
                        continue;
                    }
                    member.sendFinalText(piece, p.tail);
                } else {
                    member.send(piece);
                }

                if (p.trouble == null
                        && p.delivery.latest().delivered() > 0
                        && System.nanoTime() >= nextCheckpoint) {
                    if (!checkpoint(rid, p.delivery)) {
                        if (!requestTicketMapper.stopRequested(rid)) {
                            p.trouble = ALREADY_FINISHED;
                            break;
                        }
                        p.trouble = "CLIENT_STOP";
                        stream.interruptRead();
                    }
                    nextCheckpoint = System.nanoTime() + checkpointNanos;
                }
            }
        } catch (ReplayStore.Closed e) {
            p.trouble = requestTicketMapper.stopRequested(rid) ? "CLIENT_STOP" : ALREADY_FINISHED;
        } catch (UpstreamException e) { // 上游断了、没动静了、到时间了
            p.trouble = "UPSTREAM_" + e.getKind();
            p.fault = e;
        } catch (RuntimeException e) {
            p.trouble = "INTERNAL_ERROR";
            log.error("request {} stream error ({})", rid, e.getClass().getSimpleName());
        }
        if (stream.readCancelled()) {
            p.trouble = "CLIENT_STOP";
            p.fault = null;
        }
        try {
            if (stream.isWhole() && (p.trouble == null || p.fault != null)) {
                if (!lease.active()) {
                    p.trouble = ALREADY_FINISHED;
                    return;
                }
                UpstreamResult usage = stream.reported();
                try {
                    member.stage(
                            p.tail,
                            delivered ->
                                    usage != null
                                            ? recorder.completeStream(
                                                    call.attempt(),
                                                    call.selected().route(),
                                                    usage,
                                                    delivered)
                                            : stops.beginFinalization(rid));
                    p.sealed = true;
                } catch (ReplayStore.Closed closed) {
                    if (!requestTicketMapper.stopRequested(rid)) throw closed;
                    // STOPPING won while seal was acquiring its lock. Keep the unsealed
                    // data batch, discard the unpublished finish/usage/[DONE] frames.
                    if (p.fault == null) p.trouble = "CLIENT_STOP";
                    member.flushPage();
                }
            } else {
                member.flushPage();
            }
        } catch (ReplayStore.Closed closed) {
            // A late STOP may prevent the remaining batch from being flushed. It cannot turn
            // an earlier, independent upstream failure into a billable client cancellation.
            if (p.trouble == null || "CLIENT_STOP".equals(p.trouble)) {
                p.trouble =
                        requestTicketMapper.stopRequested(rid) ? "CLIENT_STOP" : ALREADY_FINISHED;
            }
        } catch (RuntimeException failure) {
            if (p.fault != null && !stream.isWhole()) {
                log.warn(
                        "stream {} also failed to store the last page ({})",
                        rid,
                        failure.getClass().getSimpleName());
                return;
            }
            // A connection error during COMMIT can have an ambiguous outcome.
            // Never compensate a committed receipt by overwriting it as failed.
            p.fault = null;
            p.trouble = "STORAGE_ERROR";
            log.error(
                    "stream {} could not persist final answer ({})",
                    rid,
                    failure.getClass().getSimpleName());
        }
    }

    /** 记一次进度。false = 这张单已经被别人收尾了，马上停。数据库一时出错不要紧，下次再记。 */
    private boolean checkpoint(String rid, DeliveryWindow delivery) {
        try {
            var snapshot = delivery.latest();
            if (requestTicketMapper.checkpoint(rid, snapshot.delivered()) != 1) return false;
            return true;
        } catch (RuntimeException e) {
            log.warn("request {} checkpoint failed: {}", rid, e.getMessage());
            return true;
        }
    }

    private void recordStop(UpstreamCaller.Opened call, String reason, UpstreamResult report) {
        if (report == null) {
            call.attempt().setErrorMessage(call.stream().partialUsageNote());
            recorder.stopped(call.attempt(), reason);
        } else {
            recorder.stoppedWithReport(call.attempt(), reason, call.selected().route(), report);
        }
    }

    /**
     * 有完整报告按报告收。完整无报告免输入，用户停止按实际采用的渠道规则计量。上游异常、网关异常整单免收。 顺序是先写调用记录，再动钱。数据库要是出错了，返回 false：单子停在
     * IN_FLIGHT，钱还占着，等恢复任务来收尾。 settlementService 说 false 是另一回事：单子早被别人收尾了，不用我们再动钱，所以不能再发成功标记。
     */
    private boolean settle(
            RequestTicket ticket,
            ModelPricing pricing,
            UpstreamCaller.Opened call,
            int estPrompt,
            Progress p,
            ObjectNode body) {
        String rid = ticket.getRequestId();
        if (ALREADY_FINISHED.equals(p.trouble) || !lease.active()) return false;
        UpstreamResult report = call.stream().reported();
        DeliveryWindow.Count sent = p.delivery.latest();
        try {
            boolean complete = p.sealed;
            if ("STORAGE_ERROR".equals(p.trouble)
                    && !requestTicketMapper.canReleaseAfterStorageFailure(rid)) return false;
            if (complete && report != null) {
                BigDecimal cost =
                        costCalculator.cost(
                                report.promptTokens(), report.completionTokens(), pricing);
                if (!settlementService.settleReportedStream(
                        ticket, cost, call.stream().hitOutputLimit())) return false;
                p.trouble = null; // full receipt, even if EOF replaced the trailing [DONE]
                cooldown.succeeded(call.selected().provider().getId());
                return true;
            }

            if (complete)
                p.trouble = call.stream().hitOutputLimit() ? "NO_USAGE_LIMIT" : "NO_USAGE";
            // Only committed replay pages contribute, including the drained suffix.
            // Receiving the stop command is not the end of delivery.
            log.warn(
                    "request {} ended with {}, {} tokens counted",
                    rid,
                    p.trouble,
                    sent.delivered());
            if ("CLIENT_STOP".equals(p.trouble)
                    && sent.delivered() > 0
                    && p.fault == null
                    && (report != null || !"MOCK_UTF8".equals(call.attempt().getInputMeter()))) {
                var strategy = metering.forModel(call.attempt().getUpstreamModel());
                var units =
                        strategy.estimate(
                                body.path("messages"),
                                report == null ? p.delivery.captured() : null,
                                sent.billable(),
                                ticket.getInputBytes() == null ? 0 : ticket.getInputBytes());
                if (units.tokenized())
                    return deferred.stage(
                            call, sent.delivered(), units.input(), units.output(), report, true);
                return deferred.stage(
                        call, sent.delivered(), units.input(), units.output(), report);
            }
            if (p.fault != null) {
                recorder.failed(call.attempt(), p.fault);
            } else {
                recordStop(call, p.trouble, report);
            }
            boolean explicitlyStopped = "CLIENT_STOP".equals(p.trouble);
            if (sent.delivered() > 0 && (explicitlyStopped || complete)) {
                boolean mockMeter = "MOCK_UTF8".equals(call.attempt().getInputMeter());
                int input =
                        explicitlyStopped
                                ? TokenEstimator.stoppedInput(body.path("messages"), mockMeter)
                                : 0;
                int output = sent.billable();
                if (report != null) {
                    input = Math.min(input, report.promptTokens());
                    output = Math.min(output, report.completionTokens());
                }
                if (!settlementService.settleEstimate(
                        rid, pricing, sent.delivered(), output, p.trouble, input, mockMeter))
                    return false;
            } else if (!settlementService.release(rid, p.trouble, sent.delivered())) {
                return false;
            }
            if (p.fault != null) {
                cooldown.failed(call.selected().provider(), p.fault);
            }
            return true;
        } catch (RuntimeException e) {
            log.error(
                    "request {} could not be settled, left for recovery: {} prompt tokens estimated, {} delivered, upstream reported {}",
                    rid,
                    estPrompt,
                    sent.delivered(),
                    report,
                    e);
            return false;
        }
    }
}
