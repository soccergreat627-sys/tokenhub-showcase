package com.tokenhub.billing;

import com.tokenhub.common.BizException;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.service.SupplierAccounting;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/** Import trusted Model Studio audit usage. A usage record need not contain a paid invoice.
 * Network reads happen outside this transaction. The ordinary settlement worker debits once. */
@Service
@RequiredArgsConstructor
public class BailianAudit {
    private final JdbcTemplate db;
    private final RequestTicketMapper tickets;
    private final SupplierAccounting accounting;
    private static final Pattern UUID = Pattern.compile(
            "(?i)[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}");
    private static final String PREFIX = "chatcmpl-";

    public record Pending(String requestId, String model) {}

    /** No secrets, user identifiers, prompts or invoice data go to the CLI. */
    public List<Pending> pending(long providerId) {
        if (providerId <= 0) throw invalid();
        return db.query("""
            select a.provider_response_id,a.upstream_model from requests r
              join stop_settlements ss on ss.request_id=r.request_id
              join upstream_attempts a on a.request_id=r.request_id and a.attempt_id=ss.attempt_id
             where r.state='IN_FLIGHT' and r.state_reason='AWAITING_USAGE' and r.settle_by>now(3)
               and ss.evidence is null and a.state='UNKNOWN' and a.error_type='CLIENT_STOP'
               and a.provider_id=? and a.upstream_model like 'qwen%' and a.provider_response_id is not null
             order by r.settle_by,r.request_id limit 256
            """,(rs,n)->new Pending(canonical(rs.getString(1)), rs.getString(2)), providerId)
                .stream().filter(item -> item.requestId()!=null).toList();
    }

    private static String canonical(String raw) {
        String id = raw.startsWith(PREFIX) ? raw.substring(PREFIX.length()) : raw;
        return UUID.matcher(id).matches() ? id : null;
    }

    private static int count(JsonNode token) {
        if (!token.isIntegralNumber() || !token.canConvertToInt() || token.intValue()<0) throw invalid();
        return token.intValue();
    }

    record Entry(long provider, String id, String model, int input, int output, Integer cached, String amount) {}

    // Parse the documented audit fields, not the incomplete counters from an SSE chunk.
    static Entry parse(JsonNode node) {
        var provider=node.path("providerId");
        var model=node.path("model").asString("");
        var id=canonical(node.path("request_id").asString(""));
        var status=node.path("status_code");
        boolean validStatus=status.isString()
                ? "0".equals(status.asString()) || "200".equals(status.asString())
                : status.isIntegralNumber() && status.canConvertToInt() && (status.intValue()==0 || status.intValue()==200);
        if (id==null || !provider.isIntegralNumber() || !provider.canConvertToLong() || provider.longValue()<=0
                || !BailianMetering.isQwen(model) || model.length()>128 || !validStatus) throw invalid();
        var usage=node.path("usage");
        int input=count(usage.path("input_tokens")), output=count(usage.path("output_tokens"));
        if (input==0 || output==0 || (long)input+output!=count(usage.path("total_tokens"))) throw invalid();
        var details=usage.path("prompt_tokens_details");
        if (usage.hasNonNull("prompt_tokens_details") && !details.isObject()) throw invalid();
        Integer cached=details.hasNonNull("cached_tokens") ? count(details.path("cached_tokens")) : null;
        if (cached!=null && cached>input) throw invalid();
        String paid=null;
        if (node.hasNonNull("amount")) {
            var amount=node.path("amount");
            if (!amount.isString() || !amount.asString().matches("[0-9]{1,12}([.][0-9]{1,12})?")) throw invalid();
            paid=amount.asString();
        }
        return new Entry(provider.longValue(),id,model,input,output,cached,paid);
    }

    @Transactional
    public StopEvidence.Result submit(JsonNode node, long operator) {
        var e=parse(node);
        // Discover the ticket first, then lock it in the same order as expiry and recovery.
        var ids=db.queryForList("""
            select request_id from upstream_attempts where provider_id=? and provider_response_id in (?,?)
            limit 2
            """,String.class,e.provider(),e.id(),PREFIX+e.id());
        if (ids.size()!=1) throw conflict();
        String rid=ids.getFirst();
        var ticket=tickets.lock(rid);
        if (ticket==null || ticket.getInputBytes()==null || ticket.getMaxOutputTokens()==null
                || e.input()>ticket.getInputBytes() || e.output()>ticket.getMaxOutputTokens()) throw conflict();
        // Reject aliases used by multiple attempts, including a retry or a second configured route.
        var attempts=db.queryForList("""
            select attempt_id,request_id,provider_id,provider_response_id,upstream_model,state,error_type
            from upstream_attempts where provider_response_id in (?,?) limit 2 for update
            """,e.id(),PREFIX+e.id());
        if (attempts.size()!=1) throw conflict();
        var a=attempts.getFirst();
        if (!rid.equals(a.get("request_id")) || e.provider()!=((Number)a.get("provider_id")).longValue()
                || !e.id().equals(canonical((String)a.get("provider_response_id")))
                || !e.model().equals(a.get("upstream_model")) || !"UNKNOWN".equals(a.get("state"))
                || !"CLIENT_STOP".equals(a.get("error_type"))) throw conflict();
        String attempt=(String)a.get("attempt_id");
        var stops=db.queryForList("""
            select ss.evidence,ss.audit_request_id,ss.audit_input,ss.audit_output,ss.audit_cached,
                   s.prompt_tokens,s.completion_tokens,s.amount,s.basis
              from stop_settlements ss left join provider_statements s on s.attempt_id=ss.attempt_id
             where ss.request_id=? and ss.attempt_id=? for update
            """,rid,attempt);
        if (stops.size()!=1) throw conflict();
        var stop=stops.getFirst();
        if (stop.get("basis")!=null && (!Objects.equals(stop.get("prompt_tokens"),e.input())
                || !Objects.equals(stop.get("completion_tokens"),e.output()))) throw conflict();
        if (stop.get("evidence")!=null) {
            if (!"STATEMENT".equals(stop.get("evidence")) || !e.id().equals(stop.get("audit_request_id"))
                    || !Objects.equals(stop.get("audit_input"),e.input()) || !Objects.equals(stop.get("audit_output"),e.output())
                    || !Objects.equals(stop.get("audit_cached"),e.cached())
                    || (e.amount()!=null && (!"INVOICE".equals(stop.get("basis"))
                        || new BigDecimal(e.amount()).compareTo((BigDecimal)stop.get("amount"))!=0))) throw conflict();
            return new StopEvidence.Result(true,true);
        }
        if (db.update("""
            update stop_settlements ss join requests r on r.request_id=ss.request_id
               set ss.evidence='STATEMENT',ss.audit_request_id=?,ss.audit_input=?,ss.audit_output=?,
                   ss.audit_cached=?,ss.confirmed_at=now(3),ss.confirmed_by=?
             where ss.request_id=? and ss.attempt_id=? and ss.evidence is null and r.is_stream=1
               and r.state='IN_FLIGHT' and r.state_reason='AWAITING_USAGE' and r.settle_by>now(3)
            """,e.id(),e.input(),e.output(),e.cached(),operator,rid,attempt)!=1) throw conflict();
        if (e.amount()!=null) {
            var item=new SupplierAccounting.Item(attempt,e.input(),e.output(),e.amount());
            accounting.record(new SupplierAccounting.Batch(List.of(item)),operator);
        }
        return new StopEvidence.Result(true,false);
    }

    private static BizException invalid() {
        return BizException.badRequest("INVALID_BAILIAN_AUDIT","百炼审计记录的调用号、模型、状态或用量无效");
    }

    private static BizException conflict() {
        return BizException.conflict("BAILIAN_AUDIT_CONFLICT","百炼审计记录未唯一匹配待核订单、凭证冲突或已过期");
    }
}
