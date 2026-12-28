package com.tokenhub.billing;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tokenhub.entity.LedgerEntry;
import com.tokenhub.entity.RequestTicket;
import com.tokenhub.entity.User;
import com.tokenhub.entity.Wallet;
import com.tokenhub.mapper.LedgerMapper;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.mapper.WalletMapper;
import com.tokenhub.service.ApiKeyService;
import com.tokenhub.service.UserService;
import com.tokenhub.service.WalletService;
import com.tokenhub.support.Races;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/** 同 ReservationServiceTest：不加 @Transactional，真的提交到 tokenhub_test。 */
@SpringBootTest
class SettlementServiceTest {

    @Autowired ReservationService reservationService;
    @Autowired SettlementService settlementService;
    @Autowired UserService userService;
    @Autowired ApiKeyService apiKeyService;
    @Autowired WalletService walletService;
    @Autowired WalletMapper walletMapper;
    @Autowired RequestTicketMapper requestTicketMapper;
    @Autowired LedgerMapper ledgerMapper;

    record Member(Long userId, Long apiKeyId) {}

    private Member memberWithBalance(String balance) {
        User user = userService.create("settle_" + System.nanoTime(), null);
        Long keyId = apiKeyService.create(user.getId(), "test").entity().getId();
        walletService.grant(user.getId(), new BigDecimal(balance), "seed-" + user.getId(), "test seed");
        return new Member(user.getId(), keyId);
    }

    /** 预留并推进到 IN_FLIGHT，返回 request_id。 */
    private String inFlightTicket(Member m, String hold) {
        RequestTicket t = reservationService.reserve(
                new ReserveCommand(m.userId(), m.apiKeyId(), null, new BigDecimal(hold)));
        assertThat(reservationService.markInFlight(t.getRequestId())).isTrue();
        return t.getRequestId();
    }

    @Test
    void settleChargesActualCostAndReleasesTheHold() {
        Member m = memberWithBalance("1");
        String rid = inFlightTicket(m, "0.01");

        assertThat(settlementService.settle(rid, new BigDecimal("0.004"))).isTrue();

        Wallet w = walletMapper.selectById(m.userId());
        assertThat(w.getBalance()).isEqualByComparingTo("0.996");
        assertThat(w.getReserved()).isEqualByComparingTo("0");
        assertThat(ticket(rid).getState()).isEqualTo("SUCCEEDED");
        assertThat(ticket(rid).getFinishedAt()).isNotNull();
        LedgerEntry charge = chargeEntry(rid);
        assertThat(charge.getEntryType()).isEqualTo("CHARGE");
        assertThat(charge.getAmount()).isEqualByComparingTo("-0.004");
        assertThat(ledgerSum(m)).isEqualByComparingTo(w.getBalance());           // R8: 余额 = 流水之和
    }

    @Test
    void strictModeNeverChargesMoreThanTheHold() {
        Member m = memberWithBalance("1");
        String rid = inFlightTicket(m, "0.01");

        settlementService.settle(rid, new BigDecimal("0.05"));                    // 上游报的费用比预留还多

        assertThat(walletMapper.selectById(m.userId()).getBalance()).isEqualByComparingTo("0.99");   // 只收到预留为止
        assertThat(chargeEntry(rid).getAmount()).isEqualByComparingTo("-0.01");
    }

    @Test
    void releaseGivesTheHoldBackWithoutTouchingBalance() {
        Member m = memberWithBalance("1");
        String rid = inFlightTicket(m, "0.01");

        assertThat(settlementService.release(rid, "UPSTREAM_TIMEOUT")).isTrue();

        Wallet w = walletMapper.selectById(m.userId());
        assertThat(w.getBalance()).isEqualByComparingTo("1");
        assertThat(w.getReserved()).isEqualByComparingTo("0");
        assertThat(ticket(rid).getState()).isEqualTo("FAILED");
        assertThat(ticket(rid).getStateReason()).isEqualTo("UPSTREAM_TIMEOUT");
        assertThat(chargeCount(rid)).isZero();                                     // 释放不写流水
        assertThat(settlementService.settle(rid, new BigDecimal("0.001"))).isFalse();   // 终态不可再改
        assertThat(walletMapper.selectById(m.userId()).getBalance()).isEqualByComparingTo("1");
    }

    @Test
    void tenConcurrentSettlementsChargeOnce() throws Exception {
        Member m = memberWithBalance("1");
        String rid = inFlightTicket(m, "0.01");

        int ok = Races.run(10, i -> settlementService.settle(rid, new BigDecimal("0.004")));

        assertThat(ok).isEqualTo(1);
        Wallet w = walletMapper.selectById(m.userId());
        assertThat(w.getBalance()).isEqualByComparingTo("0.996");
        assertThat(w.getReserved()).isEqualByComparingTo("0");
        assertThat(chargeCount(rid)).isEqualTo(1);
    }

    @Test
    void settleAndReleaseRacingOnlyOneWins() throws Exception {
        Member m = memberWithBalance("1");
        BigDecimal expectedBalance = new BigDecimal("1");

        for (int round = 0; round < 20; round++) {
            String rid = inFlightTicket(m, "0.01");

            int winners = Races.run(2, i -> i == 0
                    ? settlementService.settle(rid, new BigDecimal("0.004"))
                    : settlementService.release(rid, "RACE"));

            assertThat(winners).isEqualTo(1);
            String state = ticket(rid).getState();
            if (state.equals("SUCCEEDED")) {
                expectedBalance = expectedBalance.subtract(new BigDecimal("0.004"));
                assertThat(chargeCount(rid)).isEqualTo(1);
            } else {
                assertThat(state).isEqualTo("FAILED");
                assertThat(chargeCount(rid)).isZero();
            }
            Wallet w = walletMapper.selectById(m.userId());
            assertThat(w.getReserved()).isEqualByComparingTo("0");                 // 钱只动一次，预留一定放干净
            assertThat(w.getBalance()).isEqualByComparingTo(expectedBalance);
        }
        assertThat(ledgerSum(m)).isEqualByComparingTo(expectedBalance);            // R8
    }

    private RequestTicket ticket(String rid) {
        return requestTicketMapper.selectOne(new LambdaQueryWrapper<RequestTicket>().eq(RequestTicket::getRequestId, rid));
    }

    private LedgerEntry chargeEntry(String rid) {
        return ledgerMapper.selectOne(new LambdaQueryWrapper<LedgerEntry>().eq(LedgerEntry::getIdemKey, "charge:" + rid));
    }

    private long chargeCount(String rid) {
        return ledgerMapper.selectCount(new LambdaQueryWrapper<LedgerEntry>().eq(LedgerEntry::getIdemKey, "charge:" + rid));
    }

    private BigDecimal ledgerSum(Member m) {
        return ledgerMapper.selectList(new LambdaQueryWrapper<LedgerEntry>().eq(LedgerEntry::getUserId, m.userId()))
                .stream().map(LedgerEntry::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
