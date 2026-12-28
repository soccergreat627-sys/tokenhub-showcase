package com.tokenhub.billing;

import com.tokenhub.entity.RequestTicket;
import com.tokenhub.entity.User;
import com.tokenhub.service.ApiKeyService;
import com.tokenhub.service.UserService;
import com.tokenhub.service.WalletService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 一次请求的一生，单线程走一遍，每一步之后把三张表打印出来。
 * 不是为了测并发，是为了看清楚每个方法到底改了哪一行。跑完看控制台里 TRACE| 开头的行。
 */
@SpringBootTest
class BillingWalkthroughTest {

    @Autowired ReservationService reservationService;
    @Autowired SettlementService settlementService;
    @Autowired UserService userService;
    @Autowired ApiKeyService apiKeyService;
    @Autowired WalletService walletService;
    @Autowired JdbcTemplate jdbc;

    @Test
    void oneRequestFromReserveToSettleAndOneToRelease() {
        User user = userService.create("walk_" + System.nanoTime(), null);
        Long uid = user.getId();
        Long keyId = apiKeyService.create(uid, "walk").entity().getId();

        step("0. 准备：管理员给这个成员加额度 0.010", uid, () ->
                walletService.grant(uid, new BigDecimal("0.010"), "seed-" + uid, "seed"));

        RequestTicket t1 = step("1. 预留 hold=0.003（事务 1：先插单，再 UPDATE user_wallets ... WHERE balance - reserved >= 0.003）", uid, () ->
                reservationService.reserve(new ReserveCommand(uid, keyId, null, new BigDecimal("0.003"))));

        step("2. 再预留 hold=0.008：可用只剩 0.007，条件 UPDATE 影响 0 行 → 402，插的单跟着回滚", uid, () -> {
            assertThatThrownBy(() -> reservationService.reserve(new ReserveCommand(uid, keyId, null, new BigDecimal("0.008"))))
                    .isInstanceOf(InsufficientCreditException.class);
            return null;
        });

        step("3. 调上游之前 markInFlight：UPDATE requests SET state='IN_FLIGHT' WHERE request_id=? AND state='RESERVED' → 1 行", uid, () -> {
            assertThat(reservationService.markInFlight(t1.getRequestId())).isTrue();
            return null;
        });

        step("4. 再 markInFlight 一次：state 已经是 IN_FLIGHT，WHERE 对不上 → 0 行 → false（闸门）", uid, () -> {
            assertThat(reservationService.markInFlight(t1.getRequestId())).isFalse();
            return null;
        });

        step("5. （这里是调上游：不在任何事务里，几秒钟内不持有任何锁，三张表都不变）", uid, () -> null);

        step("6. 结算 actual=0.002（事务 3：先改状态当闸门 → 扣 0.002、放 0.003 → 写 CHARGE 流水）", uid, () -> {
            assertThat(settlementService.settle(t1.getRequestId(), new BigDecimal("0.002"))).isTrue();
            return null;
        });

        step("7. 重复结算：闸门 0 行 → false，钱一分没动", uid, () -> {
            assertThat(settlementService.settle(t1.getRequestId(), new BigDecimal("0.002"))).isFalse();
            return null;
        });

        step("8. 对已结算的单调 release：WHERE state IN ('RESERVED','IN_FLIGHT') 对不上 → false", uid, () -> {
            assertThat(settlementService.release(t1.getRequestId(), "LATE")).isFalse();
            return null;
        });

        RequestTicket t2 = step("9. 第二个请求：预留 hold=0.004 并 markInFlight", uid, () -> {
            RequestTicket t = reservationService.reserve(new ReserveCommand(uid, keyId, null, new BigDecimal("0.004")));
            reservationService.markInFlight(t.getRequestId());
            return t;
        });

        step("10. 上游超时 → release：单子 FAILED、预留退回、余额不动、不写流水", uid, () -> {
            assertThat(settlementService.release(t2.getRequestId(), "UPSTREAM_TIMEOUT")).isTrue();
            return null;
        });

        // 不变量（方案 9.5）：余额 = 流水之和；预留 = 没结束的单的 hold 之和
        BigDecimal balance = jdbc.queryForObject("select balance from user_wallets where user_id = ?", BigDecimal.class, uid);
        BigDecimal ledgerSum = jdbc.queryForObject("select coalesce(sum(amount), 0) from wallet_ledger where user_id = ?", BigDecimal.class, uid);
        BigDecimal reserved = jdbc.queryForObject("select reserved from user_wallets where user_id = ?", BigDecimal.class, uid);
        BigDecimal openHolds = jdbc.queryForObject(
                "select coalesce(sum(hold_amount), 0) from requests where user_id = ? and state in ('RESERVED','IN_FLIGHT')", BigDecimal.class, uid);
        System.out.println("TRACE| 不变量：balance " + balance.toPlainString() + " = 流水之和 " + ledgerSum.toPlainString()
                + "；reserved " + reserved.toPlainString() + " = 未结束单的 hold 之和 " + openHolds.toPlainString());
        assertThat(balance).isEqualByComparingTo(ledgerSum);
        assertThat(reserved).isEqualByComparingTo(openHolds);
    }

    private interface Step<T> { T run(); }

    private <T> T step(String title, Long uid, Step<T> body) {
        T result = body.run();
        System.out.println("TRACE| " + title);
        dump(uid);
        return result;
    }

    private void dump(Long uid) {
        Map<String, Object> w = jdbc.queryForMap("select balance, reserved from user_wallets where user_id = ?", uid);
        System.out.println("TRACE|   user_wallets : balance=" + plain(w.get("balance")) + " reserved=" + plain(w.get("reserved"))
                + " 可用=" + ((BigDecimal) w.get("balance")).subtract((BigDecimal) w.get("reserved")).toPlainString());
        List<Map<String, Object>> rs = jdbc.queryForList(
                "select right(request_id, 6) rid, state, hold_amount, state_reason, finished_at from requests where user_id = ? order by id", uid);
        System.out.println("TRACE|   requests     : " + (rs.isEmpty() ? "(空)" : ""));
        for (Map<String, Object> r : rs) {
            System.out.println("TRACE|       ..." + r.get("rid") + "  state=" + r.get("state") + "  hold=" + plain(r.get("hold_amount"))
                    + (r.get("state_reason") == null ? "" : "  reason=" + r.get("state_reason"))
                    + (r.get("finished_at") == null ? "" : "  finished_at=" + r.get("finished_at")));
        }
        List<Map<String, Object>> ls = jdbc.queryForList(
                "select entry_type, amount, idem_key from wallet_ledger where user_id = ? order by id", uid);
        System.out.println("TRACE|   wallet_ledger: ");
        for (Map<String, Object> l : ls) {
            System.out.println("TRACE|       " + l.get("entry_type") + "  " + plain(l.get("amount")) + "  " + l.get("idem_key"));
        }
    }

    private static String plain(Object decimal) {
        return ((BigDecimal) decimal).stripTrailingZeros().toPlainString();
    }
}
