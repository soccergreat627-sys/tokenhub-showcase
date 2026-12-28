package com.tokenhub.service;

import com.tokenhub.common.BizException;
import com.tokenhub.mapper.ReconciliationMapper;
import com.tokenhub.mapper.UserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/** 对账：钱包、流水、请求单、调用记录，四张表两两比一比，挑出对不上的。只查不改。 */
@Service
@RequiredArgsConstructor
public class ReconciliationService {

    /** 每条检查最多列这么多行。mapper 里都是 limit 101，比它多一行。 */
    private static final int MAX_ROWS = 100;

    private final ReconciliationMapper mapper;
    private final UserMapper userMapper;
    private final UsageHistory usageHistory;
    private final com.tokenhub.payment.PaymentAudit paymentAudit;

    /** 一条检查的结果。rows 是对不上的行，空的就是 ok；more 是后面还有没列出来的。 */
    public record Check(String code, String title, String level, boolean ok, List<Map<String, Object>> rows, boolean more) {}

    /** 整份报告。ok 只看 MUST 那几条，NOTICE 是提醒，不算账错。 */
    public record Report(boolean ok, OffsetDateTime checkedAt, Map<String, Object> totals, List<Check> checks) {}

    /**
     * 挨个查账，把答案收到一份报告里。
     * 都在同一个可重复读的事务里：整份报告看的是同一瞬间的数据，像拍了一张照片。拍照不加锁，别人照样能扣钱。
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Report run(Long userId) {
        if (userId != null && userMapper.selectById(userId) == null) {
            throw BizException.notFound("USER_NOT_FOUND", "user " + userId + " not found");
        }
        long firstId = mapper.firstRequestWithCallRecord();
        List<Check> checks = List.of(
                // 一、钱包对不对
                must("BALANCE", "余额 = 所有流水加起来", mapper.balanceDiffersFromLedger(userId)),
                must("RESERVED", "占着的钱 = 没结束的单子占的钱加起来", mapper.reservedDiffersFromOpenRequests(userId)),
                must("OVERDRAWN", "余额不比占着的钱少", mapper.overdrawn(userId)),
                // 二、单子和扣款，一张对一条
                must("CHARGE_PER_SUCCESS", "每张成功的单，都扣了本人一次钱", mapper.succeededWithoutProperCharge(userId)),
                must("SUCCESS_PER_CHARGE", "每次扣钱，都有一张成功的单", mapper.chargedWithoutSuccess(userId)),
                // 三、扣的数对不对，有没有漏记
                must("CHARGE_AMOUNT", "扣的数 = 用量 × 当时的价格", mapper.chargeDiffersFromUsage(userId)),
                must("ONE_ANSWER", "每张成功的单，都有对应的调用记录", mapper.succeededWithoutOneAnswer(userId, firstId)),
                // 四、提醒：账没错，但该有人看一眼
                notice("STUCK", "卡住超过 15 分钟的单", mapper.stuckRequests(userId)),
                notice("PLATFORM_PAID", "需核实的上游成本", mapper.callsNobodyPaidFor(userId)),
                notice("UNDER_HELD", "占少了的单", mapper.costAboveHold(userId)),
                must("PAYMENT_LEDGER", "支付、退款事件与钱包流水逐单相符", paymentAudit.mismatches(userId)),
                notice("REFUND_PENDING", "退款已确认，仍待支付通知或余额冲正", paymentAudit.pending(userId)));

        boolean ok = checks.stream().filter(c -> c.level().equals("MUST")).allMatch(Check::ok);
        Map<String, Object> totals = mapper.totals(userId, firstId);
        totals.put("archivedRequests", usageHistory.archivedCount(userId));
        return new Report(ok, OffsetDateTime.now(ZoneOffset.UTC), totals, checks);
    }

    private static Check must(String code, String title, List<Map<String, Object>> rows) {
        return check(code, title, "MUST", rows);
    }

    private static Check notice(String code, String title, List<Map<String, Object>> rows) {
        return check(code, title, "NOTICE", rows);
    }

    /** 一行都没查出来，就是没问题。 */
    private static Check check(String code, String title, String level, List<Map<String, Object>> rows) {
        boolean more = rows.size() > MAX_ROWS;
        List<Map<String, Object>> shown = more ? rows.subList(0, MAX_ROWS) : rows;
        shown.forEach(row -> row.replaceAll((column, value) -> forPage(value)));
        return new Check(code, title, level, rows.isEmpty(), shown, more);
    }

    /** 金额变成字符串再给页面，不会丢小数；时间带上时区。 */
    private static Object forPage(Object value) {
        if (value instanceof BigDecimal money) {
            return money.toPlainString();
        }
        if (value instanceof LocalDateTime time) {
            return time.atOffset(ZoneOffset.UTC);
        }
        return value;
    }
}
