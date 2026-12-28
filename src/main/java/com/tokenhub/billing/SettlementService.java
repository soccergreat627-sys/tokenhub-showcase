package com.tokenhub.billing;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tokenhub.entity.LedgerEntry;
import com.tokenhub.entity.RequestTicket;
import com.tokenhub.mapper.LedgerMapper;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.mapper.WalletMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

@Slf4j
@Service
@RequiredArgsConstructor
public class SettlementService {

    private final RequestTicketMapper requestTicketMapper;
    private final CostCalculator calculator;
    private final WalletMapper walletMapper;
    private final LedgerMapper ledgerMapper;
    private final com.tokenhub.upstream.AttemptRecorder recorder;

    /** HTTP 已经结束。按请求、调用、流水、钱包的顺序加锁。 */
    @Transactional
    public boolean settleAnswer(String requestId, BigDecimal cost, com.tokenhub.upstream.UpstreamCaller.Answer answer) {
        RequestTicket ticket=requestTicketMapper.lock(requestId);
        if(!"IN_FLIGHT".equals(ticket.getState())) return false;
        recorder.completed(answer.attempt(),answer.selected().route(),answer.result());
        var body = answer.result().body();
        boolean limited = body != null && "length".equals(body.path("choices").path(0).path("finish_reason").asString(""));
        return post(ticket,cost,"REPORTED",null,limited ? "OUTPUT_LIMIT" : null,null);
    }

    /** 非流式：整篇回答拿到手了，按上游报的用量收。 */
    @Transactional
    public boolean settle(String requestId, BigDecimal actualCost) {
        return settle(requestId, actualCost, "REPORTED", null, null);
    }

    /**
     * 事务 3：结算。true = 这次结算生效；false = 这张单已经被收尾过（重复结算或已释放），没动钱。
     * usageSource 说的是按谁的数收：REPORTED 上游报的，ESTIMATED 我们数的。后两个只有流式才有：发出去多少、为什么没说完。
     */
    @Transactional
    public boolean settle(String requestId, BigDecimal actualCost, String usageSource, Integer deliveredTokens, String reason) {
        if (actualCost == null || actualCost.signum() < 0) {
            throw new IllegalArgumentException("actualCost must be >= 0");
        }
        if (!"REPORTED".equals(usageSource)) throw new IllegalArgumentException("use settleEstimate for estimates");
        return post(find(requestId),actualCost,usageSource,deliveredTokens,reason,null);
    }

    /** 上游漏报免收输入。用户中断只收交付前已处理的文本及保守估算的输出。 */
    @Transactional
    public boolean settleEstimate(String rid, com.tokenhub.entity.ModelPricing pricing, int delivered, int output, String reason, int input, boolean mockMeter) {
        boolean missingUsage = "NO_USAGE".equals(reason) || "NO_USAGE_LIMIT".equals(reason);
        if (!(missingUsage || "CLIENT_GONE".equals(reason) || "CLIENT_STOP".equals(reason))
                || output <= 0 || output > delivered) throw new IllegalArgumentException("invalid estimated charge");
        RequestTicket ticket = find(rid);
        int billed = Math.min(output, ticket.getMaxOutputTokens());
        if (!pricing.getId().equals(ticket.getPricingId()) || input < 0 || input > ticket.getInputBytes())
            throw new IllegalArgumentException("invalid input quote");
        int chargeableInput = missingUsage ? 0 : input;
        String rule = missingUsage ? "OUTPUT_ONLY" : (mockMeter ? "STOP_MOCK" : "STOP_TEXT");
        ticket.setBilledInputTokens(chargeableInput);
        ticket.setEstimateRule(rule);
        return post(ticket, calculator.cost(chargeableInput, billed, pricing), "ESTIMATED", delivered, reason, billed);
    }

    private boolean post(RequestTicket ticket, BigDecimal actualCost, String usageSource, Integer deliveredTokens,
                         String reason, Integer estimatedOutput) {
        String requestId=ticket.getRequestId();

        // ① 闸门：只有一个人能把 IN_FLIGHT 改成 SUCCEEDED
        if (requestTicketMapper.markSucceeded(requestId, usageSource, deliveredTokens, reason,
                ticket.getBilledInputTokens(), estimatedOutput, ticket.getEstimateRule()) != 1) {
            return false;
        }

        return debit(ticket, actualCost);
    }

    /** 必须先持久化供应商用量。恢复线程和在线结算通过同一行争夺唯一的扣款权。 */
    @Transactional
    public boolean settleReportedStream(RequestTicket held, BigDecimal actualCost, boolean limited) {
        if (actualCost == null || actualCost.signum() < 0)
            throw new IllegalArgumentException("invalid stream cost");
        if (requestTicketMapper.finishReportedStream(held, limited ? "OUTPUT_LIMIT" : null) != 1) return false;
        return debit(held, actualCost);
    }

    // Only after the pending -> succeeded update, in the same transaction.
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void debitStopped(RequestTicket ticket, BigDecimal amount) {
        if (amount.signum() < 0) throw new IllegalArgumentException("invalid stop cost");
        debit(ticket, amount);
    }

    private boolean debit(RequestTicket ticket, BigDecimal actualCost) {
        String requestId = ticket.getRequestId();
        // 严格模式：实收 = min(精确费用, 预留)。超出只可能是估算配错了，记日志告警
        BigDecimal hold = ticket.getHoldAmount();
        BigDecimal charged = actualCost.min(hold);
        if (actualCost.compareTo(hold) > 0) {
            log.warn("request {} cost {} exceeds hold {}, charging only the hold", requestId, actualCost, hold);
        }

        // ② 流水：负数表示扣款；idem_key 唯一，再兜一层底
        LedgerEntry entry = new LedgerEntry();
        entry.setUserId(ticket.getUserId());
        entry.setEntryType("CHARGE");
        entry.setAmount(charged.negate());
        entry.setIdemKey("charge:" + requestId);
        ledgerMapper.insert(entry);
        // ③ 最后才锁住高竞争的钱包行。失败时整笔事务一起回滚。
        if (walletMapper.settle(ticket.getUserId(), hold, charged) != 1) {
            throw new IllegalStateException("wallet missing for user " + ticket.getUserId());
        }
        return true;
    }

    /** 释放：预留退回，余额不动，不写流水。false = 已被收尾。 */
    @Transactional
    public boolean release(String requestId, String reason) {
        return release(requestId, reason, null);
    }

    @Transactional
    public boolean release(String requestId, String reason, Integer delivered) {
        RequestTicket ticket = find(requestId);
        if (requestTicketMapper.markFailed(requestId, reason, delivered) != 1) {
            return false;
        }
        if (walletMapper.release(ticket.getUserId(), ticket.getHoldAmount()) != 1) {
            throw new IllegalStateException("wallet missing for user " + ticket.getUserId());
        }
        return true;
    }

    private RequestTicket find(String requestId) {
        RequestTicket ticket = requestTicketMapper.selectOne(
                new LambdaQueryWrapper<RequestTicket>().eq(RequestTicket::getRequestId, requestId));
        if (ticket == null) {
            throw new IllegalArgumentException("unknown request " + requestId);
        }
        return ticket;
    }
}