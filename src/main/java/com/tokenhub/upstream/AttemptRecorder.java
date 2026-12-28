package com.tokenhub.upstream;

import com.tokenhub.billing.CostCalculator;
import com.tokenhub.billing.ReservationService;
import com.tokenhub.common.BizException;
import com.tokenhub.common.Ulid;
import com.tokenhub.entity.ModelRoute;
import com.tokenhub.entity.UpstreamAttempt;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.mapper.UpstreamAttemptMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

/** 给每一次上游调用记账：调之前先插一行，调完把结果写上。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AttemptRecorder {

    private static final int MAX_ERROR_LENGTH = 500;                      // 这两个是表里那两列的长度，太长会插不进去
    private static final int MAX_RESPONSE_ID_LENGTH = 128;

    private final ReservationService reservationService;
    private final RequestTicketMapper requestTicketMapper;
    private final UpstreamAttemptMapper attemptMapper;
    private final CostCalculator costCalculator;
    private final ProcurementLimits limits;

    /** 先记后调。确认单子没被别人收尾，和插记录，在同一个事务里。 */
    @Transactional
    public UpstreamAttempt prepare(String requestId, int attemptNo, RouteSelector.Selected selected) {
        return prepare(requestId, attemptNo, selected, false);
    }

    @Transactional
    public UpstreamAttempt prepareAcrossLanes(String requestId, int attemptNo, RouteSelector.Selected selected) {
        return prepare(requestId, attemptNo, selected, true);
    }

    private UpstreamAttempt prepare(String requestId, int attemptNo, RouteSelector.Selected selected, boolean pooled) {
        boolean ours = attemptNo == 1
                ? reservationService.markInFlight(requestId)               // 第一家：RESERVED → IN_FLIGHT
                : requestTicketMapper.lockIfInFlight(requestId) == 1;      // 后面几家：还得是 IN_FLIGHT
        if (!ours) {
            if (requestTicketMapper.stopRequested(requestId))
                throw BizException.conflict("CLIENT_STOP", "stopped before upstream call");
            throw BizException.conflict("REQUEST_ALREADY_FINISHED", "request was already finished");
        }
        UpstreamAttempt attempt = new UpstreamAttempt();
        attempt.setAttemptId(Ulid.next());
        attempt.setRequestId(requestId);
        attempt.setAttemptNo(attemptNo);
        attempt.setRouteId(selected.route().getId());
        attempt.setProviderId(selected.provider().getId());
        attempt.setUpstreamModel(selected.route().getUpstreamModel());
        // Freeze the upstream contract before doing any network I/O, including retries.
        attempt.setQuotedInput(selected.route().getCostInputPerMillion());
        attempt.setQuotedOutput(selected.route().getCostOutputPerMillion());
        attempt.setCancellationMode(selected.provider().getCancellationMode());
        attempt.setInputMeter(selected.provider().getInputMeter());
        attempt.setState("PREPARED");
        attemptMapper.insert(attempt);
        // Last operation before COMMIT. No upstream I/O can occur if the daily budget is exhausted.
        limits.commit(attempt, selected, pooled);
        return attempt;
    }

    /** 成功：写上用量和我们付的成本。 */
    public void completed(UpstreamAttempt attempt, ModelRoute route, UpstreamResult result) {
        attempt.setState("COMPLETED");
        report(attempt, route, result);
        finish(attempt);
    }

    /** 在钱包事务前提交，保留宕机后按已确认用量结算的依据。 */
    public boolean completeStream(UpstreamAttempt attempt, ModelRoute route, UpstreamResult result, int delivered) {
        if (delivered < 0) throw new IllegalArgumentException("negative delivery");
        report(attempt, route, result);
        if (attemptMapper.completeStream(attempt, delivered) == 0) return false;
        attempt.setState("COMPLETED");
        return true;
    }

    private void report(UpstreamAttempt attempt, ModelRoute route, UpstreamResult result) {
        attempt.setHttpStatus(200);
        String task = result.responseId();
        if (task != null && !task.isBlank() && task.length() <= MAX_RESPONSE_ID_LENGTH
                && task.chars().noneMatch(Character::isISOControl)) attempt.setProviderResponseId(task);
        attempt.setPromptTokens(result.promptTokens());
        attempt.setCompletionTokens(result.completionTokens());
        attempt.setCost(costCalculator.routeCost(result.promptTokens(), result.completionTokens(), route));
    }

    /** 没成功：说不清上游收没收钱的记 UNKNOWN、成本留空；确定没收的记 FAILED、成本 0。 */
    public void failed(UpstreamAttempt attempt, UpstreamException e) {
        attempt.setState(e.isBillingUnknown() ? "UNKNOWN" : "FAILED");
        attempt.setHttpStatus(e.getUpstreamStatus() == 0 ? null : e.getUpstreamStatus());
        attempt.setErrorType(e.getKind().name());
        String message = e.getUpstreamMessage() == null ? e.getMessage() : e.getMessage() + ": " + e.getUpstreamMessage();
        attempt.setErrorMessage(cut(message, MAX_ERROR_LENGTH));
        attempt.setCost(e.isBillingUnknown() ? null : BigDecimal.ZERO);
        finish(attempt);
    }

    /** 流式：上游没抛错，可是也没有用量可记：成员走了、说完了却没报用量、单子已经被别人收尾了、我们自己出错。上游收没收钱，说不清。 */
    public void stopped(UpstreamAttempt attempt, String reason) {
        attempt.setState("UNKNOWN");
        attempt.setErrorType(reason);
        finish(attempt);
    }

    /** 停止时可能已拿到完整用量。保留采购成本，但不能让恢复任务当作已交付的 COMPLETED 重收全价。 */
    public void stoppedWithReport(UpstreamAttempt attempt, String reason, ModelRoute route, UpstreamResult result) {
        report(attempt, route, result);
        stopped(attempt, reason);
    }

    private static String cut(String text, int max) {
        return text == null || text.length() <= max ? text : text.substring(0, max);
    }

    private void finish(UpstreamAttempt attempt) {
        if (attemptMapper.finish(attempt) != 1) {                          // 0 行：这一行已经被别人收过尾了
            log.warn("attempt {} was already finished by someone else", attempt.getAttemptId());
        }
    }
}
