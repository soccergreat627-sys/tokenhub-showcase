package com.tokenhub.billing;

import com.tokenhub.common.BizException;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.service.SupplierAccounting;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/** Admin-confirmed evidence has a separate write path from ordinary procurement imports.
 * No secret, prompt or user ID is needed in the supplier file. */
@Service
public class StopEvidence {
    private final JdbcTemplate db;
    private final RequestTicketMapper tickets;
    private final SupplierAccounting accounting;
    private final boolean isolated;
    private final ProviderMetering metering;

    public StopEvidence(JdbcTemplate db, RequestTicketMapper tickets, SupplierAccounting accounting,
                        @Value("${tokenhub.settlement.isolated-bill:false}") boolean isolated,
                        ProviderMetering metering) {
        this.metering = metering;
        this.db=db;
        this.tickets=tickets;
        this.accounting=accounting;
        this.isolated=isolated;
    }

    private static final String COST="[0-9]{1,12}([.][0-9]{1,12})?";
    public record Detail(@NotBlank @Pattern(regexp="[A-Z0-9]{26}") String attemptId,
                         @NotBlank @Size(max=128) String providerResponseId,
                         @NotBlank @Size(max=128) String model,
                         @NotNull @PositiveOrZero @JsonDeserialize(using=SupplierAccounting.TokenCount.class) Integer promptTokens,
                         @NotNull @Positive @JsonDeserialize(using=SupplierAccounting.TokenCount.class) Integer completionTokens,
                         @NotBlank @Pattern(regexp=COST) String amount) {}
    public record Isolated(@NotBlank @Pattern(regexp="[A-Z0-9]{26}") String attemptId,
                           @NotBlank @Size(max=128) String providerResponseId,
                           @NotBlank String model, @NotNull @Positive Long minuteEpoch,
                           @NotNull @JsonDeserialize(using=SupplierAccounting.TokenCount.class) Integer calls,
                           @NotNull @Positive @JsonDeserialize(using=SupplierAccounting.TokenCount.class) Integer totalTokens,
                           @NotBlank @Pattern(regexp=COST) String amount, @AssertTrue boolean settled) {}
    public record Result(boolean accepted, boolean replayed) {}
    private record Match(String rid, String evidence, int maxInput, int maxOutput, long provider,
                         Integer total, BigDecimal paid) {}

    private Match lock(String id,String response,String model,String type) {
        var ids=db.queryForList("select request_id from stop_settlements where attempt_id=?",String.class,id);
        if (ids.size()!=1) throw rejected();
        String rid=ids.getFirst();
        var ticket=tickets.lock(rid);
        var r=db.queryForMap("""
            select a.attempt_id,a.provider_id,a.upstream_model,a.provider_response_id,
                   ss.evidence,ss.total_tokens,ss.total_paid,ss.audit_request_id
              from stop_settlements ss join upstream_attempts a
                on a.attempt_id=ss.attempt_id and a.request_id=ss.request_id
             where ss.request_id=? and a.state='UNKNOWN' and a.error_type='CLIENT_STOP' for update
            """,rid);
        if (r.get("audit_request_id")!=null || !Objects.equals(r.get("attempt_id"),id) || response==null || response.isBlank()
            || !response.equals(r.get("provider_response_id")) || !Objects.equals(model,r.get("upstream_model")))
            throw rejected();
        Long provider=(Long)r.get("provider_id");
        String evidence=(String)r.get("evidence");
        if (evidence!=null && !type.equals(evidence)) throw rejected();
        if (evidence==null && (!"IN_FLIGHT".equals(ticket.getState()) ||
            !"AWAITING_USAGE".equals(ticket.getStateReason()) ||
            !ticket.getSettleBy().isAfter(tickets.now()))) throw rejected();
        if (db.queryForObject("""
            select count(*) from upstream_attempts where provider_id=? and provider_response_id=?
            """,Long.class,provider,response)!=1L) throw rejected();
        return new Match(rid,evidence,ticket.getInputBytes(),ticket.getMaxOutputTokens(),provider,
                         (Integer)r.get("total_tokens"),(BigDecimal)r.get("total_paid"));
    }

    @Transactional
    public Result submit(Detail item,long operator) {
        var m=lock(item.attemptId(),item.providerResponseId(),item.model(),"STATEMENT");
        if (item.promptTokens()==null || item.promptTokens()<0 || item.promptTokens()>m.maxInput()
              || item.completionTokens()==null || item.completionTokens()<1 || item.completionTokens()>m.maxOutput()
              || item.amount()==null || !item.amount().matches(COST)) throw rejected();
        var row=new SupplierAccounting.Item(item.attemptId(),item.promptTokens(),item.completionTokens(),item.amount());
        accounting.record(new SupplierAccounting.Batch(List.of(row)),operator);
        if (m.evidence()!=null) return new Result(true,true);
        confirm(m,"STATEMENT",null,null,operator);
        return new Result(true,false);
    }

    // Explicitly opt-in only for a dedicated canary key. The operator checks key identity
    // in the provider console. A shared minute is never apportioned across users.
    @Transactional
    public Result isolated(Isolated bill,long operator) {
        if (!isolated) throw BizException.forbidden("ISOLATED_ONLY","普通渠道禁止按分钟账单扣款");
        if (!metering.forModel(bill.model()).allowsMinuteTotal() || !bill.settled() || bill.calls()!=1
                || bill.totalTokens()<=0 || bill.minuteEpoch()%60!=0) throw rejected();
        var m=lock(bill.attemptId(),bill.providerResponseId(),bill.model(),"TOTAL");
        BigDecimal paid=new BigDecimal(bill.amount());
        long start=bill.minuteEpoch();
        if (bill.totalTokens()>(long)m.maxInput()+m.maxOutput() ||
            db.queryForObject("""
               select count(*) from upstream_attempts a
               where a.attempt_id=? and a.started_at>=from_unixtime(?) and a.ended_at<from_unixtime(?)
                 and now(3)>=from_unixtime(?) and a.quoted_input=a.quoted_output and a.quoted_input>0
                 and a.quoted_input * ? = ? * 1000000
                 and not exists (select 1 from upstream_attempts b where b.provider_id=a.provider_id
                      and b.id<>a.id and b.started_at<from_unixtime(?)
                      and (b.ended_at is null or b.ended_at>=from_unixtime(?)))
                 and not exists (select 1 from provider_statements s where s.attempt_id=a.attempt_id)
               """,Integer.class,bill.attemptId(),start,start+60,start+60,bill.totalTokens(),paid,start+60,start)!=1)
            throw rejected();
        if (m.evidence()!=null) {
            if (!Objects.equals(m.total(),bill.totalTokens()) || paid.compareTo(m.paid())!=0) throw rejected();
            return new Result(true,true);
        }
        confirm(m,"TOTAL",bill.totalTokens(),paid,operator);
        return new Result(true,false);
    }

    private void confirm(Match match,String evidence,Integer total,BigDecimal amount,long operator) {
        if (db.update("""
            update stop_settlements s join requests r on r.request_id=s.request_id
               set s.evidence=?,s.total_tokens=?,s.total_paid=?,s.confirmed_at=now(3),s.confirmed_by=?
             where s.request_id=? and s.evidence is null and r.state='IN_FLIGHT'
               and r.state_reason='AWAITING_USAGE' and r.settle_by>now(3)
            """,evidence,total,amount,operator,match.rid())!=1) throw rejected();
    }

    private static BizException rejected() {
        return BizException.conflict("STOP_PROOF_CONFLICT","凭证不匹配、存在歧义或已超过核账期限");
    }
}
