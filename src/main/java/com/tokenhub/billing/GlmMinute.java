package com.tokenhub.billing;

import com.tokenhub.common.BizException;
import com.tokenhub.service.SupplierAccounting.TokenCount;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.math.BigDecimal;
import java.util.*;

import static com.tokenhub.billing.StopAllocation.Method.*;
import static com.tokenhub.billing.StopAllocation.Sample;

/** Settled FlashX minutes only. Provider identity must cover exactly one dedicated
 * supplier key and no off-gateway activity. Never infer input/output from a total. */
@Service
public class GlmMinute {
    private static final String MODEL="glm-4-flashx-250414";
    private final JdbcTemplate db;
    private final Set<Long> providers;

    public GlmMinute(JdbcTemplate db, @Value("${tokenhub.settlement.glm-dedicated-providers:}") String configured) {
        this.db=db;
        providers=new HashSet<>();
        if (!configured.isBlank())
            for (String part:configured.split(",")) providers.add(Long.parseLong(part.strip()));
    }

    public record Bill(@NotNull @Positive Long providerId,@NotBlank String model,
                       @NotNull @Positive Long minuteEpoch,
                       @NotNull @Positive @Max(10000) @JsonDeserialize(using=TokenCount.class) Integer calls,
                       @NotNull @Positive @JsonDeserialize(using=TokenCount.class) Integer totalTokens,
                       @NotBlank @Pattern(regexp="[0-9]{1,12}([.][0-9]{1,12})?") String amount,
                       @AssertTrue boolean settled,@AssertTrue boolean dedicatedKey) {}
    public record Report(boolean replayed,String mode,long knownTokens,long unknownTokens,long residual,
                         long unallocated,String supplierPaid,List<Map<String,Object>> allocations) {}

    private record Candidate(Sample sample,String rid) {}

    private static BizException mismatch() {
        return BizException.conflict("GLM_BILL_CONFLICT","分钟账单与渠道、调用范围、进价或已登记凭证不匹配");
    }

    private void allowed(long provider) {
        if (!providers.contains(provider))
            throw BizException.forbidden("DEDICATED_GLM_ONLY","仅允许已配置的智谱独占渠道核对汇总账单");
    }

    @Transactional(readOnly=true)
    public Report report(long provider,long minute) {
        allowed(provider);
        return read(provider,minute,false);
    }

    private Report read(long provider,long minute,boolean replayed) {
        var rows=db.queryForList("""
                select * from glm_minutes where provider_id=? and minute_epoch=?
                """,provider,minute);
        if (rows.isEmpty()) throw BizException.notFound("GLM_MINUTE_NOT_FOUND","尚未登记此分钟");
        var r=rows.getFirst();
        var items=db.queryForList("""
            select g.attempt_id attemptId,g.estimated_input estimatedInput,g.estimated_output estimatedOutput,
                   g.max_output maxOutput,g.rate_weight rateWeight,g.equal_extra equalExtra,
                   g.capped_extra cappedExtra,g.weighted_extra weightedExtra,
                   cast((g.estimated_input+g.estimated_output+g.capped_extra)*a.quoted_input/1000000 as decimal(24,12)) simulatedCost,
                   cast(least(r.hold_amount,(g.estimated_input*p.input_per_million+
                     (g.estimated_output+g.capped_extra)*p.output_per_million)/1000000) as decimal(24,12)) simulatedCharge,
                   cast(-l.amount as char) walletCharge
              from glm_stop_allocations g join upstream_attempts a on a.attempt_id=g.attempt_id
              join requests r on r.request_id=a.request_id join model_pricing p on p.id=r.pricing_id
              left join wallet_ledger l on l.idem_key=concat('charge:',a.request_id) and l.user_id=r.user_id
             where g.provider_id=? and g.minute_epoch=? order by g.attempt_id
            """,provider,minute);
        long known=((Number)r.get("known_tokens")).longValue();
        return new Report(replayed,(String)r.get("mode"),known,((Number)r.get("total_tokens")).longValue()-known,
                ((Number)r.get("residual")).longValue(),((Number)r.get("unallocated")).longValue(),
                ((BigDecimal)r.get("total_paid")).toPlainString(),items);
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Report submit(Bill bill,long operator) {
        long provider=bill.providerId(), start=bill.minuteEpoch();
        allowed(provider);
        if (!bill.settled() || !bill.dedicatedKey() || !MODEL.equals(bill.model()) || start<=0 ||
                start%60!=0 || start>253402300740L || bill.calls()<1 || bill.calls()>10000 || bill.totalTokens()<1)
            throw mismatch();
        BigDecimal paid=new BigDecimal(bill.amount());
        // Serialize imports for this key, including duplicate uploads on different nodes.
        if (db.queryForList("select id from providers where id=? for update",Long.class,provider).isEmpty())
            throw mismatch();
        var prior=db.queryForList("select * from glm_minutes where provider_id=? and minute_epoch=?",provider,start);
        if (!prior.isEmpty()) {
            var row=prior.getFirst();
            if (!bill.calls().equals(row.get("calls")) || !bill.totalTokens().equals(row.get("total_tokens"))
                    || paid.compareTo((BigDecimal)row.get("total_paid"))!=0) throw mismatch();
            return read(provider,start,true);
        }

        // Reject a partially observed minute, including requests straddling either boundary.
        // Only the configured model is included in the supplier's matching invoice line.
        var ids=db.queryForList("""
            select request_id from upstream_attempts
             where provider_id=? and upstream_model=? and now(3)>=from_unixtime(?)
               and started_at<from_unixtime(?) and (ended_at is null or ended_at>=from_unixtime(?))
             order by request_id limit 10001
            """,String.class,provider,MODEL,start+60,start+60,start);
        if (ids.size()!=bill.calls() || new HashSet<>(ids).size()!=ids.size()) throw mismatch();
        // The settlement worker locks requests first. Take the same order before reading evidence.
        String params=String.join(",",Collections.nCopies(ids.size(),"?"));
        var locked=db.queryForList("select request_id from requests where request_id in ("+params+
                ") order by request_id for update",String.class,ids.toArray());
        if (locked.size()!=ids.size()) throw mismatch();
        var rows=db.queryForList("""
            select a.attempt_id,a.request_id,a.attempt_no,a.state,a.error_type,a.quoted_input,a.quoted_output,
                   a.prompt_tokens,a.completion_tokens,a.provider_response_id,a.upstream_model,
                   cast(a.started_at>=from_unixtime(?) and a.ended_at<from_unixtime(?) as signed) contained,
                   ss.evidence,ss.fallback_input,ss.fallback_output,ss.total_tokens,
                   r.max_output_tokens,r.input_bytes,r.state_reason,r.state ticket_state,r.estimate_rule,
                   timestampdiff(microsecond,r.first_content_at,r.stop_at) active_us,
                   timestampdiff(microsecond,r.stop_at,a.ended_at) closing_us,
                   s.basis,s.prompt_tokens sp,s.completion_tokens sc,s.amount invoice
              from upstream_attempts a join requests r on r.request_id=a.request_id
              left join stop_settlements ss on ss.attempt_id=a.attempt_id and ss.request_id=r.request_id
              left join provider_statements s on s.attempt_id=a.attempt_id
             where a.provider_id=? and a.upstream_model=? and a.started_at<from_unixtime(?)
               and (a.ended_at is null or a.ended_at>=from_unixtime(?))
             order by a.request_id limit 10001 for update
            """,start,start+60,provider,MODEL,start+60,start);
        if (!ids.equals(rows.stream().map(r->r.get("request_id")).toList())) throw mismatch();

        List<Candidate> unknown=new ArrayList<>();
        Set<String> seen=new HashSet<>();
        long known=0,local=0,upper=0;
        for (var row:rows) {
            BigDecimal rate=(BigDecimal)row.get("quoted_input");
            if (!MODEL.equals(row.get("upstream_model")) || !Integer.valueOf(1).equals(row.get("attempt_no"))
                    || row.get("contained")==null || ((Number)row.get("contained")).intValue()!=1
                    || rate==null || rate.signum()<=0 || !rate.equals(row.get("quoted_output"))
                    || paid.movePointRight(6).compareTo(rate.multiply(BigDecimal.valueOf(bill.totalTokens())))!=0)
                throw mismatch();
            String response=(String)row.get("provider_response_id");
            if (response==null || response.isBlank() || !seen.add(response)) throw mismatch();
            boolean completed="COMPLETED".equals(row.get("state"));
            boolean stop="UNKNOWN".equals(row.get("state")) && "CLIENT_STOP".equals(row.get("error_type"))
                    && row.get("fallback_input")!=null;
            if ((!completed && !stop) || "TOTAL".equals(row.get("evidence"))) throw mismatch();
            Integer in=(Integer)row.get("prompt_tokens"),out=(Integer)row.get("completion_tokens");
            if (row.get("basis")!=null) {
                if (!"INVOICE".equals(row.get("basis")) || (in!=null && !in.equals(row.get("sp")))
                        || (out!=null && !out.equals(row.get("sc")))) throw mismatch();
                in=(Integer)row.get("sp");
                out=(Integer)row.get("sc");
                if (rate.multiply(BigDecimal.valueOf((long)in+out)).compareTo(
                        ((BigDecimal)row.get("invoice")).movePointRight(6))!=0) throw mismatch();
            }
            if (in!=null && out!=null && (completed || "RECEIPT".equals(row.get("evidence")) ||
                    "INVOICE".equals(row.get("basis")))) {
                known+=(long)in+out;
                continue;
            }
            if (!stop || in!=null || out!=null || row.get("evidence")!=null ||
                    !("AWAITING_USAGE".equals(row.get("state_reason")) && "IN_FLIGHT".equals(row.get("ticket_state"))
                      || "CLIENT_STOP".equals(row.get("state_reason")) && "SUCCEEDED".equals(row.get("ticket_state"))
                        && Set.of("STOP_TEXT","STOP_BPE").contains(Objects.toString(row.get("estimate_rule"),""))))
                throw mismatch();
            int input=(Integer)row.get("fallback_input"),output=(Integer)row.get("fallback_output");
            int max=(Integer)row.get("max_output_tokens"),inputLimit=(Integer)row.get("input_bytes");
            if (output<1 || output>max || input>inputLimit) throw mismatch();
            // Timing is a proxy only. A missing or unreliable signal disables weights for the whole batch.
            long weight=weight((Number)row.get("active_us"),(Number)row.get("closing_us"),output);
            var sample=new Sample((String)row.get("attempt_id"),input,output,max,weight);
            unknown.add(new Candidate(sample,(String)row.get("request_id")));
            local+=(long)input+output;
            upper+=(long)inputLimit+max;
        }
        long remaining=bill.totalTokens()-known;
        if (unknown.isEmpty() || remaining<unknown.size() || remaining>upper) throw mismatch();
        long residual=remaining-local;
        String mode="SIMULATION";
        long unallocated=0;
        List<Sample> samples=unknown.stream().map(Candidate::sample).toList();
        if (samples.size()==1) {
            var only=unknown.getFirst();
            // Only this unambiguous branch may provide evidence to the existing debit worker.
            int changed=db.update("""
                update stop_settlements ss join requests r on r.request_id=ss.request_id
                   set ss.evidence='TOTAL',ss.total_tokens=?,ss.total_paid=?,ss.confirmed_by=?,ss.confirmed_at=now(3)
                 where ss.request_id=? and ss.attempt_id=? and ss.evidence is null and r.state='IN_FLIGHT'
                   and r.state_reason='AWAITING_USAGE' and r.settle_by>now(3)
                """,remaining,paid.multiply(BigDecimal.valueOf(remaining)).divide(
                    BigDecimal.valueOf(bill.totalTokens()),12,java.math.RoundingMode.UNNECESSARY),
                    operator,only.rid(),only.sample().id());
            mode=changed==1 ? "EXACT_TOTAL":"LATE_TOTAL";
        }
        var capped=StopAllocation.split(samples,residual,CAPPED);
        if (unknown.size()>1) unallocated=capped.unallocated();
        db.update("""
            insert into glm_minutes(provider_id,minute_epoch,calls,total_tokens,total_paid,
               known_tokens,residual,unresolved,mode,unallocated,recorded_by)
            values (?,?,?,?,?,?,?,?,?,?,?)
            """,provider,start,bill.calls(),bill.totalTokens(),paid,known,residual,
                unknown.size(),mode,unallocated,operator);
        if (unknown.size()>1) {
            var equal=StopAllocation.split(samples,residual,EQUAL);
            var weighted=StopAllocation.split(samples,residual,WEIGHTED);
            db.batchUpdate("""
                insert into glm_stop_allocations(attempt_id,provider_id,minute_epoch,estimated_input,estimated_output,
                    max_output,rate_weight,equal_extra,capped_extra,weighted_extra) values (?,?,?,?,?,?,?,?,?,?)
                """,samples,256,(s,sample)->{
                String id=sample.id();
                s.setString(1,id);
                s.setLong(2,provider);
                s.setLong(3,start);
                s.setInt(4,sample.input());
                s.setInt(5,sample.output());
                s.setInt(6,sample.maxOutput());
                s.setLong(7,sample.weight());
                s.setInt(8,equal.extra().get(id));
                s.setInt(9,capped.extra().get(id));
                s.setInt(10,weighted.extra().get(id));
            });
        }
        return read(provider,start,false);
    }

    private static long weight(Number active,Number closing,int output) {
        if (active==null || closing==null || active.longValue()<=0 || closing.longValue()<=0 || output<2) return 0;
        return Math.max(1,Math.round(1000.0*output*closing.longValue()/active.longValue()));
    }
}
