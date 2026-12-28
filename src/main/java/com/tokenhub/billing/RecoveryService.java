package com.tokenhub.billing;

import com.tokenhub.entity.ModelPricing;
import com.tokenhub.entity.RequestTicket;
import com.tokenhub.entity.UpstreamAttempt;
import com.tokenhub.mapper.ModelPricingMapper;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.mapper.UpstreamAttemptMapper;
import com.tokenhub.upstream.AttemptRecorder;
import com.tokenhub.stream.ReplayStore;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

/** 网关死的时候没跑完的单，怎么收尾。只管一张，挑哪些单、什么时候跑，是 RecoveryJob 的事。 */
@Service
@RequiredArgsConstructor
public class RecoveryService {

    /** 单子和调用记录上都写这个：是恢复任务收的尾。 */
    public static final String RECOVERED = "RECOVERED";

    public enum Outcome { ALREADY_FINISHED, RELEASED, CHARGED }

    private final RequestTicketMapper ticketMapper;
    private final UpstreamAttemptMapper attemptMapper;
    private final ModelPricingMapper pricingMapper;
    private final AttemptRecorder recorder;
    private final CostCalculator costCalculator;
    private final SettlementService settlementService;
    private final ReplayStore replayStore;

    /** 先锁，再看，再动手，都在一个事务里。仅有进度快照无法证明回答已完成。 */
    @Transactional
    public Outcome finish(String requestId) {
        RequestTicket ticket = ticketMapper.lock(requestId);                   // 1. 单子和它的调用记录都锁住。
        if ("AWAITING_USAGE".equals(ticket.getStateReason()) ||
                !List.of("RESERVED", "IN_FLIGHT").contains(ticket.getState())) {
            return Outcome.ALREADY_FINISHED;
        }
        List<UpstreamAttempt> calls = attemptMapper.lockByRequest(requestId);  //    万一那边还活着，它也改不动了

        UpstreamAttempt answered = null;                                       // 2. 看：上游报过用量没有
        for (UpstreamAttempt call : calls) {
            if (call.getState().equals("COMPLETED")) {
                answered = call;
            } else if (call.getState().equals("PREPARED")) {
                recorder.stopped(call, RECOVERED);                             //    没等到结果的：上游收没收钱，说不清
            }
        }

        Integer delivered = ticket.getDeliveredTokens();                       // 3. 收尾
        // A sealed zero-output answer can still have billable prompt tokens.
        // Legacy streams have no replay pages and retain their original policy.
        boolean complete = answered != null && delivered != null &&
                (Boolean.TRUE.equals(ticket.getReplayEnabled())
                        ? "FINALIZING".equals(ticket.getStateReason()) && replayStore.hasCompleteReply(requestId)
                        : delivered > 0);
        if (!complete) {
            settlementService.release(requestId, RECOVERED);
            return Outcome.RELEASED;
        }
        ModelPricing pricing = pricingMapper.selectById(ticket.getPricingId());
        BigDecimal cost = costCalculator.cost(answered.getPromptTokens(), answered.getCompletionTokens(), pricing);
        settlementService.settle(requestId, cost, "REPORTED", delivered, RECOVERED);
        return Outcome.CHARGED;
    }
}
