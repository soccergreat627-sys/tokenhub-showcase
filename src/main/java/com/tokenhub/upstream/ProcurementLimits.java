package com.tokenhub.upstream;

import com.tokenhub.billing.CostCalculator;
import com.tokenhub.common.BizException;
import com.tokenhub.entity.UpstreamAttempt;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Date;
import java.util.Map;
import java.util.Set;

/**
 * 每次尝试在发 HTTP 之前，按冻结进价、输入字节和允许的最大输出占用 UTC 当日预算。
 * 一单可能尝试多家。即便上游没有报告或用户免单，也不把预算退回给下一次调用。
 * 这是请求准入约束，不能约束供应商的实际出账。
 */
@Service
public class ProcurementLimits {
    private final JdbcTemplate db;
    private final CostCalculator calculator;
    private final MeterRegistry metrics;
    private final BigDecimal daily;
    private final BigDecimal perAttempt;
    private final boolean enabled;
    private final GlmStreamRisk glmRisk;

    public ProcurementLimits(JdbcTemplate db, CostCalculator calculator, MeterRegistry metrics, Environment env,
                             @Value("${tokenhub.procurement.daily-per-provider:0}") BigDecimal daily,
                             @Value("${tokenhub.procurement.per-attempt:0}") BigDecimal perAttempt) {
        this.db = db;
        this.calculator = calculator;
        this.metrics = metrics;
        this.daily = daily;
        this.perAttempt = perAttempt;
        this.glmRisk = new GlmStreamRisk(db, env);
        this.enabled = env.matchesProfiles("production") || daily.signum() != 0 || perAttempt.signum() != 0;
        if (enabled && (daily.signum() <= 0 || perAttempt.signum() <= 0 ||
                perAttempt.compareTo(daily) > 0 || daily.compareTo(BigDecimal.TEN.pow(12)) >= 0 ||
                daily.stripTrailingZeros().scale() > 12 || perAttempt.stripTrailingZeros().scale() > 12)) {
            throw new IllegalArgumentException("Set 0 < procurement per-attempt <= daily-per-provider (DECIMAL 24,12)");
        }
    }

    private record Limits(int bytes, int output, boolean stream, Date day, int lanes, long user) {}

    @Transactional(propagation = Propagation.MANDATORY)
    public void commit(UpstreamAttempt attempt, RouteSelector.Selected selected, boolean pooled) {
        boolean glm = GlmStreamRisk.applies(selected.provider().getBaseUrl());
        if (!enabled && !glm) return;
        Long provider = attempt.getProviderId();
        Limits units = db.queryForObject("""
                select input_bytes,max_output_tokens,is_stream,utc_date(),
                       coalesce((select if(group_cap is null,1,8) from procurement_days
                                  where provider_id=? and budget_day=utc_date() and lane=0),0),user_id
                from requests
                 where request_id=? and state='IN_FLIGHT' and state_reason is null
                """, (row,i) -> new Limits(row.getInt(1),row.getInt(2),row.getBoolean(3),row.getDate(4),row.getInt(5),row.getLong(6)), provider,
                attempt.getRequestId());
        if (!enabled && units != null && !units.stream) return;
        if (!enabled) throw refuse("GLM_STREAM_BUDGET_REQUIRED");
        if (units == null || units.bytes <= 0 || units.output <= 0)
            throw refuse("MISSING_USAGE_CAP");
        if (units.stream && !"DISCONNECT".equals(attempt.getCancellationMode()))
            throw refuse("UNVERIFIED_CANCELLATION");
        BigDecimal exposure = calculator.routeCost(units.bytes, units.output, selected.route());
        if (exposure == null || exposure.signum() < 0) throw refuse("MISSING_SUPPLIER_QUOTE");
        if (exposure.compareTo(perAttempt) > 0) throw refuse("ATTEMPT_BUDGET_EXCEEDED");
        if (glm && units.stream) {
            String reason = glmRisk.reserve(provider, units.day, units.user, attempt.getAttemptId(), exposure, units.output);
            if (reason != null) throw refuse(reason);
        }

        // Write only attempt-specific rows before taking the daily lock. A denial rolls them back.
        db.update("""
                insert into procurement_commitments(attempt_id,provider_id,budget_day,exposure) values (?,?,?,?)
                """, attempt.getAttemptId(), provider, units.day, exposure);
        if (units.lanes == 0) {
            openDay(provider, units.day);
            // Another node may have initialized a different limit while this transaction waited.
            commitAcrossLanes(provider, units.day, exposure);
        } else if (units.lanes == 1) {
            spend(provider, units.day, 0, daily, null, exposure);
        } else if (pooled) {
            commitAcrossLanes(provider, units.day, exposure);
        } else {
            int lane = Math.floorMod(attempt.getAttemptId().hashCode(), LANES);
            if (!trySpend(provider, units.day, lane, laneCap(lane), daily, exposure)) {
                // Roll back the entire preparation before acquiring multiple rows in ascending order.
                throw new NeedsPooledBudget();
            }
        }
    }

    private static final int LANES = 8;
    static final class NeedsPooledBudget extends RuntimeException {}

    private BigDecimal laneCap(int lane) {
        BigDecimal portion = daily.divide(BigDecimal.valueOf(LANES), 12, java.math.RoundingMode.DOWN);
        return lane == 0 ? daily.subtract(portion.multiply(BigDecimal.valueOf(LANES - 1))) : portion;
    }

    private void openDay(Long provider, Date day) {
        boolean split = daily.compareTo(perAttempt.multiply(BigDecimal.valueOf(LANES))) >= 0;
        var args = new java.util.ArrayList<Object[]>();
        for (int lane = 0; lane < (split ? LANES : 1); lane++) {
            args.add(new Object[] { provider, day, lane, split ? laneCap(lane) : daily, split ? daily : null });
        }
        db.batchUpdate("""
                insert into procurement_days(provider_id,budget_day,lane,daily_cap,group_cap)
                values (?,?,?,?,?) on duplicate key update provider_id=provider_id
                """, args);
    }

    private boolean trySpend(Long provider, Date day, int lane, BigDecimal cap, BigDecimal group, BigDecimal amount) {
        return db.update("""
                update procurement_days set committed=committed+?
                 where provider_id=? and budget_day=? and lane=? and daily_cap=? and group_cap <=> ?
                   and committed<=daily_cap-?
                """, amount, provider, day, lane, cap, group, amount) == 1;
    }

    private void spend(Long provider, Date day, int lane, BigDecimal cap, BigDecimal group, BigDecimal amount) {
        if (!trySpend(provider, day, lane, cap, group, amount)) throw refuse("PROVIDER_BUDGET_CLOSED");
    }

    private record Lane(int number, BigDecimal cap, BigDecimal group, BigDecimal available) {}

    private void commitAcrossLanes(Long provider, Date day, BigDecimal exposure) {
        var lanes = db.query("""
                select lane,daily_cap,group_cap,daily_cap-committed
                  from procurement_days force index (primary) where provider_id=? and budget_day=?
                 order by lane for update
                """, (r,i) -> new Lane(r.getInt(1),r.getBigDecimal(2),r.getBigDecimal(3),r.getBigDecimal(4)),
                provider, day);
        if (lanes.size() != 1 && lanes.size() != LANES) throw refuse("PROVIDER_BUDGET_CLOSED");
        boolean split = lanes.size() == LANES;
        BigDecimal available = BigDecimal.ZERO;
        for (int i = 0; i < lanes.size(); i++) {
            Lane lane = lanes.get(i);
            if (lane.number != i || (split ? laneCap(i) : daily).compareTo(lane.cap) != 0 ||
                    (split ? lane.group == null || daily.compareTo(lane.group) != 0 : lane.group != null))
                throw refuse("PROVIDER_BUDGET_CLOSED");
            available = available.add(lane.available);
        }
        if (available.compareTo(exposure) < 0) throw refuse("PROVIDER_BUDGET_CLOSED");
        BigDecimal left = exposure;
        for (Lane lane : lanes) {
            if (left.signum() == 0) break;
            BigDecimal amount = left.min(lane.available);
            if (amount.signum() > 0) spend(provider, day, lane.number, lane.cap, lane.group, amount);
            left = left.subtract(amount);
        }
        if (left.signum() != 0) throw refuse("PROVIDER_BUDGET_CLOSED");
    }

    public boolean enabled() { return enabled; }

    // This refusal has not made a network request. The caller may still try another eligible route.
    static final class Denied extends BizException {
        Denied(String reason, int maxOutput) {
            super("GLM_STREAM_STOP_LIMIT".equals(reason) ? org.springframework.http.HttpStatus.BAD_REQUEST
                    : org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, reason, switch (reason) {
                case "GLM_STREAM_STOP_LIMIT" -> "该渠道今天有尚未核清成本的主动停止，请将输出上限设为 "
                        + maxOutput + " Token 或更低。本次未调用该渠道。";
                case "GLM_STREAM_USER_RISK" -> "该账号当前的智谱风险额度不足，请等待在途请求结算。";
                case "GLM_STREAM_PROVIDER_RISK" -> "智谱渠道风险额度不足，暂不接收新的流式调用。";
                case "GLM_STREAM_BUDGET_REQUIRED" -> "智谱流式请求需要配置采购预算。";
                default -> "Supplier spending policy refused this attempt";
            });
        }
    }

    public boolean eligible(RouteSelector.Selected selected, boolean stream) {
        return !enabled || (selected.route().getCostInputPerMillion() != null &&
                selected.route().getCostOutputPerMillion() != null &&
                (!stream || "DISCONNECT".equals(selected.provider().getCancellationMode())));
    }

    Denied refuse(String reason) {
        metrics.counter("tokenhub.procurement.denied","reason",reason).increment();
        return new Denied(reason, glmRisk.stopMaxOutput());
    }

    private long count(String name, String via) {
        var found = metrics.find(name);
        if (via != null) found = found.tag("via", via);
        return (long) found.counters().stream().mapToDouble(io.micrometer.core.instrument.Counter::count).sum();
    }

    public Map<String,Object> status() {
        return status(Set.of());
    }

    public Map<String,Object> status(Set<String> hiddenProviders) {
        String excluded = hiddenProviders.isEmpty() ? ""
                : " and provider_id not in (select id from providers where name in (:hidden))";
        var query = new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(db);
        var state = new java.util.LinkedHashMap<String,Object>(Map.of("enabled", enabled, "dailyPerProvider", daily.toPlainString(),
                "perAttempt", perAttempt.toPlainString(),
                "localStops", count("tokenhub.stream.stop.interrupted","local"),
                "notifiedStops", count("tokenhub.stream.stop.interrupted","redis"),
                "polledStops", count("tokenhub.stream.stop.interrupted","poll"),
                "notificationErrors", count("tokenhub.stream.stop.hint.errors",null),
                "sweepErrors", count("tokenhub.stream.stop.sweep.errors",null),
                "overloaded", count("tokenhub.admission.rejected",null),
                "days", query.queryForList("""
                select provider_id providerId, budget_day budgetDay, cast(sum(daily_cap) as char) dailyCap,
                       cast(sum(committed) as char) committed, cast(sum(daily_cap-committed) as char) available
                from procurement_days where budget_day=utc_date()
                """ + excluded + " group by provider_id,budget_day order by provider_id", Map.of("hidden",hiddenProviders))));
        state.put("glmRisk",glmRisk.snapshot());
        return state;
    }
}
