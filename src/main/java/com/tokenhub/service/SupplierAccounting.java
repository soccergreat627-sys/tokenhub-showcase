package com.tokenhub.service;

import com.tokenhub.common.BizException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.math.BigDecimal;
import java.util.*;

/** A supplier invoice changes the platform's cost only. Customer charges are immutable. */
@Service
@RequiredArgsConstructor
public class SupplierAccounting {
    private final JdbcTemplate db;
    private final com.tokenhub.config.DemoMode demo;

    // Reject decimals before Jackson can truncate them, including -0.5 becoming zero.
    public static final class TokenCount extends ValueDeserializer<Integer> {
        @Override
        public Integer deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
                return context.reportInputMismatch(Integer.class, "Token 用量必须为非负整数");
            }
            return parser.getIntValue();
        }
    }

    public record Item(@NotBlank @Pattern(regexp="[A-Z0-9]{26}") String attemptId,
                       @JsonDeserialize(using=TokenCount.class) @NotNull @PositiveOrZero Integer promptTokens,
                       @JsonDeserialize(using=TokenCount.class) @NotNull @PositiveOrZero Integer completionTokens,
                       @Pattern(regexp="[0-9]{1,12}([.][0-9]{1,12})?") String amount) {}
    public record Batch(@NotEmpty @Size(max=1000) List<@NotNull @Valid Item> entries) {}

    public record Preview(int matched, List<String> unmatched, List<String> usageDifferences,
                          String pricedCost, int unpriced, int legacy, int recorded, int replayed) {}

    @Transactional(readOnly=true)
    public Preview compare(Batch batch) {
        return evaluate(batch, null);
    }

    @Transactional
    public Preview record(Batch batch, long operator) {
        return evaluate(batch, operator);
    }

    private Preview evaluate(Batch batch, Long operator) {
        var input = new TreeMap<String,Item>();
        for (Item item : batch.entries()) {
            if (input.put(item.attemptId(), item) != null)
                throw BizException.badRequest("DUPLICATE_ATTEMPT", "同一批中存在重复调用号");
        }
        var params = String.join(",", Collections.nCopies(input.size(), "?"));
        var rows = db.queryForList("""
            select a.attempt_id id,a.prompt_tokens prompt,a.completion_tokens completion,a.state,
                   a.quoted_input inPrice,a.quoted_output outPrice,a.cancellation_mode mode
              from upstream_attempts a where a.attempt_id in (
            """ + params + ") order by a.attempt_id" + (operator == null ? "" : " for update"),
            input.keySet().toArray());
        if (operator != null && rows.size() != input.size())
            throw BizException.badRequest("UNKNOWN_ATTEMPT", "存在未匹配调用，整批未导入");
        List<String> differences = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        int unpriced = 0, legacy = 0, recorded = 0, replayed = 0;
        for (var row : rows) {
            String id = (String)row.get("id");
            Item item = input.remove(id);
            if (!item.promptTokens().equals(row.get("prompt")) || !item.completionTokens().equals(row.get("completion")))
                differences.add(id);
            BigDecimal in = (BigDecimal)row.get("inPrice"), out = (BigDecimal)row.get("outPrice");
            if (row.get("mode") == null) legacy++;
            BigDecimal amount = null;
            if (item.amount() != null) amount = new BigDecimal(item.amount());
            else if (in != null && out != null)
                amount = in.multiply(BigDecimal.valueOf(item.promptTokens()))
                        .add(out.multiply(BigDecimal.valueOf(item.completionTokens()))).movePointLeft(6);
            if (amount == null || amount.compareTo(BigDecimal.TEN.pow(12)) >= 0 || "PREPARED".equals(row.get("state"))) {
                if (operator != null) throw BizException.badRequest("UNPRICED_ATTEMPT", "有未结束、金额越界或缺少采购价的调用，整批未导入");
                unpriced++;
                continue;
            }
            total = total.add(amount);
            if (operator == null) continue;
            String basis = item.amount() == null ? "QUOTED_USAGE" : "INVOICE";
            // The source attempt is locked first. A conflicting replay rolls back the entire batch.
            if (db.queryForObject("""
                    select count(*) from stop_settlements where attempt_id=? and
                     ((audit_request_id is not null and (audit_input<>? or audit_output<>?))
                      or (evidence='TOTAL' and (total_tokens<>?+? or total_paid<>?)))
                    """,Integer.class,id,item.promptTokens(),item.completionTokens(),
                        item.promptTokens(),item.completionTokens(),amount)!=0)
                throw BizException.conflict("STATEMENT_CONFLICT", "与已核实停流凭证冲突");
            var old = db.queryForList("""
                select amount,prompt_tokens,completion_tokens,basis from provider_statements where attempt_id=? for update
                """, id);
            if (!old.isEmpty()) {
                var prior = old.getFirst();
                if (amount.compareTo((BigDecimal)prior.get("amount")) != 0 || !basis.equals(prior.get("basis"))
                        || !item.promptTokens().equals(prior.get("prompt_tokens"))
                        || !item.completionTokens().equals(prior.get("completion_tokens")))
                    throw BizException.conflict("STATEMENT_CONFLICT", "与已登记账单冲突，整批未导入");
                replayed++;
                continue;
            }
            db.update("""
                insert into provider_statements(attempt_id,prompt_tokens,completion_tokens,amount,basis,recorded_by)
                values(?,?,?,?,?,?)
                """,id,item.promptTokens(),item.completionTokens(),amount,basis,operator);
            recorded++;
        }
        return new Preview(rows.size(), List.copyOf(input.keySet()), differences,
                total.stripTrailingZeros().toPlainString(), unpriced, legacy, recorded, replayed);
    }

    record Statement(String amount, String basis) {}

    Map<String,Statement> byRequest(String rid) {
        var entries = new HashMap<String,Statement>();
        db.query("""
            select s.attempt_id,s.amount,s.basis from upstream_attempts a
            join provider_statements s on s.attempt_id=a.attempt_id where a.request_id=?
            """, rs -> {
                entries.put(rs.getString(1), new Statement(rs.getBigDecimal(2).toPlainString(), rs.getString(3)));
            },rid);
        return entries;
    }

    // Sum the attempts before joining a single wallet charge. One failed route can have a real cost.
    private static final String BASE = """
        with recent as (
            select r.request_id,r.state,r.state_reason,r.user_id,r.created_at,r.model_id
            from requests r where r.created_at>=now(3)-interval 24 hour and r.state in ('SUCCEEDED','FAILED')
              and (:owner is null or r.user_id=:owner) and not %s
        ), attempts as (
            select a.request_id, count(*) calls,
                   sum(coalesce(s.amount,z.total_paid,a.cost,0)) knownCost,
                   sum(s.amount is null and z.total_paid is null and a.cost is null) missing,
                   sum(s.basis='INVOICE' or z.total_paid is not null) invoices,
                   sum(s.basis='QUOTED_USAGE') quotes,
                   sum(s.amount is null and a.prompt_tokens is not null and a.completion_tokens is not null and a.cost is not null) reports
            from recent r join upstream_attempts a on a.request_id=r.request_id
            left join provider_statements s on s.attempt_id=a.attempt_id
            left join stop_settlements z on z.attempt_id=a.attempt_id and z.request_id=a.request_id and z.evidence='TOTAL'
            group by a.request_id
        ), orders as (
            select r.request_id rid,r.state_reason reason,r.created_at created,r.model_id,
                   coalesce(-l.amount,0) revenue,coalesce(a.knownCost,0) knownCost,
                   coalesce(a.calls,0) calls,coalesce(a.missing,0) missing,
                   coalesce(a.invoices,0) invoices,coalesce(a.quotes,0) quotes,coalesce(a.reports,0) reports,
                   ((r.state='SUCCEEDED') <> (l.id is not null) or
                    (r.state='SUCCEEDED' and a.request_id is null) or coalesce(a.missing,0)>0) pending
            from recent r left join attempts a on r.request_id=a.request_id
            left join wallet_ledger l on l.idem_key=concat('charge:',r.request_id)
                and l.user_id=r.user_id and l.entry_type='CHARGE'
        )
        """;

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> margins(Long user) {
        var query = new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(db);
        Map<String,Object> params = new HashMap<>();
        params.put("owner",user);
        String base = BASE.formatted(demo.archiveSql(params));
        var summary = query.queryForMap(base + """
            select count(*) orders, coalesce(sum(pending),0) pending,
                   coalesce(sum(missing),0) missingAttempts,
                   coalesce(sum(not pending and revenue<knownCost),0) losses,
                   cast(coalesce(sum(revenue),0) as char) revenue,
                   cast(coalesce(sum(knownCost),0) as char) knownCost,
                   cast(coalesce(sum(if(pending,0,revenue-knownCost)),0) as char) comparableMargin
            from orders
            """, params);
        summary.put("items", query.queryForList(base + """
            select o.rid,m.name model,o.reason,o.calls,o.missing,o.invoices,o.quotes,o.reports,
                   cast(o.revenue as char) revenue,cast(o.knownCost as char) knownCost,
                   if(o.pending,null,cast(o.revenue-o.knownCost as char)) margin
              from orders o left join models m on o.model_id=m.id
             order by o.created desc,o.rid desc limit 50
            """,params));
        return summary;
    }
}
