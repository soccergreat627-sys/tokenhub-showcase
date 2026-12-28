package com.tokenhub.billing;

import com.tokenhub.entity.RequestTicket;
import com.tokenhub.mapper.ModelPricingMapper;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.upstream.AttemptRecorder;
import com.tokenhub.upstream.UpstreamCaller;
import com.tokenhub.upstream.UpstreamResult;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Objects;

/** The stop acknowledges a finished stream, not a debit. The row lock serializes
 * evidence, expiry, recovery and workers on other gateways. No network I/O here. */
@Service
public class StopSettlements {
    private final JdbcTemplate db;
    private final RequestTicketMapper tickets;
    private final ModelPricingMapper prices;
    private final AttemptRecorder recorder;
    private final CostCalculator calculator;
    private final SettlementService wallet;
    private final int seconds;
    private final BigDecimal cachePrice;

    public StopSettlements(JdbcTemplate db, RequestTicketMapper tickets, ModelPricingMapper prices,
                           AttemptRecorder recorder, CostCalculator calculator, SettlementService wallet,
                           @Value("${tokenhub.settlement.wait-seconds:120}") int seconds,
                           @Value("${tokenhub.settlement.bailian-cache-per-million:}") String cache) {
        cachePrice=cache.isBlank() ? null : new BigDecimal(cache);
        if (cachePrice!=null && (cachePrice.signum()<0 || cachePrice.scale()>6 ||
                cachePrice.compareTo(BigDecimal.TEN.pow(12))>=0))
            throw new IllegalArgumentException("invalid cache price");
        if (seconds < 1 || seconds > 86400) throw new IllegalArgumentException("invalid settlement wait");
        this.db=db;
        this.tickets=tickets;
        this.prices=prices;
        this.recorder=recorder;
        this.calculator=calculator;
        this.wallet=wallet;
        this.seconds=seconds;
    }

    @Transactional
    public boolean stage(UpstreamCaller.Opened call, int delivered, int input, int output, UpstreamResult report) {
        return stage(call,delivered,input,output,report,false);
    }

    @Transactional
    public boolean stage(UpstreamCaller.Opened call, int delivered, int input, int output, UpstreamResult report, boolean bpe) {
        var attempt=call.attempt();
        String rid=attempt.getRequestId();
        var ticket=tickets.lock(rid);
        if (ticket==null || !"IN_FLIGHT".equals(ticket.getState()) || !"STOPPING".equals(ticket.getStateReason()))
            return false;
        if (input<0 || input>ticket.getInputBytes() || output<1 || delivered<=0 || (!bpe && output>delivered)
                || (bpe && !"glm-4-flashx-250414".equals(attempt.getUpstreamModel())))
            throw new IllegalArgumentException("invalid fallback units");

        if (report==null) {
            attempt.setErrorMessage(call.stream().partialUsageNote());
            recorder.stopped(attempt,"CLIENT_STOP");
        } else {
            recorder.stoppedWithReport(attempt,"CLIENT_STOP",call.selected().route(),report);
        }
        boolean receipt=report!=null && report.promptTokens()>=0 && report.completionTokens()>0
                && report.completionTokens()<=ticket.getMaxOutputTokens();
        if (db.update("""
            insert into stop_settlements(request_id,attempt_id,fallback_input,fallback_output,evidence,glm_bpe,cached_input_price)
            select request_id,attempt_id,?,?,?,?,? from upstream_attempts
             where request_id=? and attempt_id=? and state='UNKNOWN' and error_type='CLIENT_STOP'
            """, input, Math.min(output,ticket.getMaxOutputTokens()), receipt ? "RECEIPT":null,bpe,
                attempt.getUpstreamModel()!=null && attempt.getUpstreamModel().startsWith("qwen") ? cachePrice:null,rid,attempt.getAttemptId())!=1) throw new IllegalStateException("missing stop attempt");
        if (db.update("""
            update requests set state_reason='AWAITING_USAGE', delivered_tokens=?,
                settle_by=timestampadd(second,?,now(3)), last_checkpoint_at=now(3)
            where request_id=? and is_stream=1 and state='IN_FLIGHT' and state_reason='STOPPING'
            """,delivered,seconds,rid)!=1) throw new IllegalStateException("lost stop claim");
        return !receipt || resolve(rid);
    }

    /** One order per transaction. A worker crash leaves the durable row eligible again. */
    @Transactional
    public boolean resolve(String rid) {
        RequestTicket ticket=tickets.lock(rid);
        if (ticket==null || !"IN_FLIGHT".equals(ticket.getState()) || !"AWAITING_USAGE".equals(ticket.getStateReason()))
            return false;
        var row=db.queryForMap("""
            select ss.evidence, ss.fallback_input, ss.fallback_output, ss.total_tokens,
                   a.prompt_tokens, a.completion_tokens, coalesce(ss.audit_input,s.prompt_tokens) sp,
                   coalesce(ss.audit_output,s.completion_tokens) sc,ss.audit_cached,ss.cached_input_price,
                   cast(ss.glm_bpe as signed) bpe,
                   cast(r.settle_by<=now(3) as signed) expired
              from stop_settlements ss join requests r on r.request_id=ss.request_id
              join upstream_attempts a on a.attempt_id=ss.attempt_id and a.request_id=ss.request_id
              left join provider_statements s on s.attempt_id=a.attempt_id and s.basis='INVOICE'
             where ss.request_id=? and a.state='UNKNOWN' and a.error_type='CLIENT_STOP'
             for update
            """, rid);
        String evidence=(String)row.get("evidence");
        if (evidence==null && ((Number)row.get("expired")).intValue()==0) return false;
        var price=prices.selectById(ticket.getPricingId());
        if (price==null || !Objects.equals(price.getModelId(),ticket.getModelId()))
            throw new IllegalStateException("missing pricing snapshot");

        String rule,source;
        Integer input,output;
        BigDecimal amount;
        if ("TOTAL".equals(evidence)) {
            int total=(Integer)row.get("total_tokens");
            input=output=null;
            source="ESTIMATED";
            rule="STOP_TOTAL";
            amount=calculator.cost(total,0,price).min(calculator.cost(0,total,price));
        } else {
            if (evidence==null) {
                input=(Integer)row.get("fallback_input");
                output=(Integer)row.get("fallback_output");
                source="ESTIMATED";
                rule=((Number)row.get("bpe")).intValue()==1 ? "STOP_BPE":"STOP_TEXT";
            } else {
                boolean receipt="RECEIPT".equals(evidence);
                input=(Integer)row.get(receipt ? "prompt_tokens":"sp");
                output=(Integer)row.get(receipt ? "completion_tokens":"sc");
                source="REPORTED";
                rule=receipt ? "STOP_RECEIPT":"STOP_STATEMENT";
            }
            if (input==null || input<0 || output==null || output<=0 || output>ticket.getMaxOutputTokens())
                throw new IllegalStateException("invalid stopped usage");
            amount=calculator.cost(input,output,price);
            Integer hit=(Integer)row.get("audit_cached");
            BigDecimal rate=(BigDecimal)row.get("cached_input_price");
            if ("STOP_STATEMENT".equals(rule) && hit!=null && rate!=null) {
                if (hit<0 || hit>input) throw new IllegalStateException("invalid cache count");
                BigDecimal discount=price.getInputPerMillion().subtract(rate).max(BigDecimal.ZERO);
                amount=amount.subtract(discount.multiply(BigDecimal.valueOf(hit)).movePointLeft(6));
            }
        }
        if (db.update("""
            update requests set state='SUCCEEDED',state_reason='CLIENT_STOP',usage_source=?,estimate_rule=?,
                   billed_input_tokens=?, billed_output_tokens=?, finished_at=now(3)
             where request_id=? and state='IN_FLIGHT' and state_reason='AWAITING_USAGE'
            """,source,rule,input,output,rid)!=1) throw new IllegalStateException("lost stop settlement");
        wallet.debitStopped(ticket,amount);
        return true;
    }
}
