package com.tokenhub.upstream;

import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.sql.Date;
import java.util.regex.Pattern;

/** An additional, refundable admission limit. The original supplier commitments are never released. */
final class GlmStreamRisk {
    private static final Pattern ENDPOINT = Pattern.compile(
            "(?i)https://open[.]bigmodel[.]cn[.]?(?::443)?/api/paas/v4/*");
    private final JdbcTemplate db;
    private final BigDecimal providerCap, memberCap;
    private final int stopMaxOutput;

    GlmStreamRisk(JdbcTemplate db, Environment env) {
        this.db = db;
        providerCap = env.getProperty("tokenhub.procurement.glm-risk-provider", BigDecimal.class, new BigDecimal("0.10"));
        memberCap = env.getProperty("tokenhub.procurement.glm-risk-user", BigDecimal.class, new BigDecimal("0.01"));
        stopMaxOutput = env.getProperty("tokenhub.procurement.glm-stop-max-output", Integer.class, 32);
        if (stopMaxOutput < 1) throw new IllegalArgumentException("glm-stop-max-output must be positive");
        if (memberCap.signum() <= 0 || memberCap.compareTo(providerCap) > 0 ||
                providerCap.compareTo(BigDecimal.TEN.pow(12)) >= 0 ||
                memberCap.stripTrailingZeros().scale() > 12 || providerCap.stripTrailingZeros().scale() > 12)
            throw new IllegalArgumentException("Set 0 < glm-risk-user <= glm-risk-provider (DECIMAL 24,12)");
    }

    int stopMaxOutput() { return stopMaxOutput; }

    java.util.Map<String, Object> snapshot() {
        return java.util.Map.of("providerCap", providerCap.toPlainString(), "userCap", memberCap.toPlainString(),
                "stopMaxOutput", stopMaxOutput, "providers", db.queryForList("""
                    select provider_id providerId, budget_day budgetDay, cast(occupied as char) occupied,
                           cast(daily_cap as char) cap, cast(member_cap as char) userCap
                      from glm_stream_risk_days
                     where budget_day=utc_date() and scope_id=0 order by provider_id
                    """));
    }

    static boolean applies(String url) {
        return url != null && ENDPOINT.matcher(url.strip()).matches();
    }

    // Always called in ProcurementLimits.commit's existing transaction, before the ordinary budget lanes.
    String reserve(long provider, Date day, long user, String attempt, BigDecimal amount, int output) {
        if (user <= 0 || amount.signum() <= 0) return "GLM_STREAM_INVALID_EXPOSURE";
        // Upserts take exclusive locks even when the guard already exists. Always provider before user.
        lock(provider, day, 0, providerCap);
        reclaim(provider, day);
        lock(provider, day, user, memberCap);
        if (output > stopMaxOutput && pendingStop(provider, day, user)) return "GLM_STREAM_STOP_LIMIT";
        if (!spend(provider, day, 0, providerCap, amount)) return "GLM_STREAM_PROVIDER_RISK";
        if (!spend(provider, day, user, memberCap, amount)) return "GLM_STREAM_USER_RISK";
        db.update("""
                insert into glm_stream_risk_holds(attempt_id,provider_id,budget_day,user_id,exposure)
                values(?,?,?,?,?)
                """, attempt, provider, day, user, amount);
        return null;
    }

    // A local estimate or a quote is not an invoice. A reconciled stop still occupies the risk
    // budget for this UTC day, but no longer restricts the maximum requested output.
    private boolean pendingStop(long provider, Date day, long user) {
        return !db.queryForList("""
                select 1 from glm_stream_risk_holds h force index(idx_glm_open)
                 straight_join upstream_attempts a on a.attempt_id=h.attempt_id and a.provider_id=h.provider_id
                 straight_join requests r on r.request_id=a.request_id and r.user_id=h.user_id
                 left join provider_statements s on s.attempt_id=h.attempt_id and s.basis='INVOICE'
                 left join stop_settlements ss on ss.attempt_id=h.attempt_id and ss.request_id=r.request_id
                    and ss.evidence='TOTAL' and ss.total_paid is not null and ss.total_tokens>0
                where h.provider_id=? and h.budget_day=? and h.user_id=?
                  and (r.stop_at is not null or r.state_reason='CLIENT_STOP') and s.attempt_id is null
                  and ss.attempt_id is null
                limit 1
                """, Integer.class, provider, day, user).isEmpty();
    }

    private void lock(long provider, Date day, long scope, BigDecimal cap) {
        db.update("""
                insert into glm_stream_risk_days(provider_id,budget_day,scope_id,daily_cap,member_cap)
                values(?,?,?,?,?) on duplicate key update occupied=occupied
                """, provider, day, scope, cap, memberCap);
    }

    private boolean spend(long provider, Date day, long scope, BigDecimal cap, BigDecimal amount) {
        // A conditional UPDATE is a current read even if the request established an earlier MVCC snapshot.
        return db.update("""
                update glm_stream_risk_days set occupied=occupied+?
                 where provider_id=? and budget_day=? and scope_id=? and daily_cap=? and member_cap=?
                   and occupied<=daily_cap-?
                """, amount, provider, day, scope, cap, memberCap, amount) == 1;
    }

    private record Receipt(String attempt, long user, BigDecimal amount) {}

    private void reclaim(long provider, Date day) {
        // Never lock another request/attempt while holding the provider guard. An old snapshot may
        // delay release, but the conditional DELETE prevents two gateways releasing the same hold.
        var receipts = db.query("""
                select h.attempt_id,h.user_id,h.exposure
                  from glm_stream_risk_holds h force index(idx_glm_open)
                  straight_join upstream_attempts a on a.attempt_id=h.attempt_id and a.provider_id=h.provider_id
                  straight_join requests r on r.request_id=a.request_id and r.user_id=h.user_id
                 where h.provider_id=? and h.budget_day=? and r.is_stream=1
                   and r.state='SUCCEEDED' and r.usage_source='REPORTED' and r.stop_at is null
                   and (r.state_reason is null or r.state_reason in ('OUTPUT_LIMIT','RECOVERED'))
                   and a.state='COMPLETED' and a.cost is not null
                   and a.prompt_tokens is not null and a.completion_tokens is not null
                """, (rs, i) -> new Receipt(rs.getString(1),rs.getLong(2),rs.getBigDecimal(3)), provider, day);
        for (var receipt : receipts) {
            if (db.update("delete from glm_stream_risk_holds where attempt_id=?", receipt.attempt) == 0) continue;
            if (db.update("""
                    update glm_stream_risk_days set occupied=occupied-?
                    where provider_id=? and budget_day=? and scope_id in (0,?) and occupied>=?
                    """, receipt.amount, provider, day, receipt.user, receipt.amount) != 2)
                throw new IllegalStateException("Invalid GLM stream risk counters");
        }
    }
}
