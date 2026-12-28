package com.tokenhub.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tokenhub.common.BizException;
import com.tokenhub.dto.GrantResult;
import com.tokenhub.entity.LedgerEntry;
import com.tokenhub.entity.User;
import com.tokenhub.mapper.LedgerMapper;
import com.tokenhub.mapper.WalletMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@Transactional
class WalletServiceTest {

    @Autowired UserService userService;
    @Autowired WalletService walletService;
    @Autowired LedgerMapper ledgerMapper;
    @Autowired WalletMapper walletMapper;

    @Test
    void grantReplayRequiresSameOwnerAmountKeyAndNote() {
        long user = userService.create("grant_" + System.nanoTime(),null).getId();
        long other = userService.create("other_" + System.nanoTime(),null).getId();
        String key = "fix-" + System.nanoTime();
        walletService.grant(user,BigDecimal.ONE,key,"trial");
        assertGrantError(user,new BigDecimal("1.000"),key,"trial","DUPLICATE_IDEMPOTENCY_KEY");
        assertGrantError(other,BigDecimal.ONE,key,"trial","GRANT_CONFLICT");
        assertGrantError(user,BigDecimal.TWO,key,"trial","GRANT_CONFLICT");
        assertGrantError(user,BigDecimal.ONE,key,"changed","GRANT_CONFLICT");
        assertThat(walletService.get(user).getBalance()).isEqualByComparingTo("1");
        assertThat(walletService.get(other).getBalance()).isZero();
        assertThat(walletService.ledger(user,null,10)).hasSize(1);
    }

    private void assertGrantError(long user, BigDecimal amount, String key, String note, String code) {
        assertThatThrownBy(()->walletService.grant(user,amount,key,note))
                .isInstanceOfSatisfying(BizException.class,e->assertThat(e.getCode()).isEqualTo(code));
    }

    @Test
    void noSilentRoundingAtServiceBoundary() {
        long user = userService.create("bounds_" + System.nanoTime(),null).getId();
        String key = "bounds-"+System.nanoTime();
        assertGrantError(user,new BigDecimal("0.0000000000001"),key,null,"INVALID_AMOUNT");
        assertGrantError(user,new BigDecimal("1000000000000"),key,null,"INVALID_AMOUNT");
        assertGrantError(user,BigDecimal.ONE," ",null,"INVALID_IDEMPOTENCY_KEY");
        assertThat(walletService.ledger(user,null,10)).isEmpty();
        walletService.grant(user,new BigDecimal("0.000000000001"),key,null);
        assertThat(walletService.get(user).getBalance()).isEqualByComparingTo("0.000000000001");
    }

    @Test
    void walletWritesRejectInvertedDirectionsAndOvercharge() {
        long user = userService.create("guards_" + System.nanoTime(),null).getId();
        walletService.grant(user,BigDecimal.TEN,"guards-"+System.nanoTime(),null);
        BigDecimal negative = BigDecimal.ONE.negate();
        assertThat(walletMapper.addBalance(user,negative)).isZero();
        assertThat(walletMapper.reserve(user,negative)).isZero();
        assertThat(walletMapper.reserve(user,BigDecimal.ONE)).isOne();
        assertThat(walletMapper.release(user,negative)).isZero();
        assertThat(walletMapper.release(user,BigDecimal.TWO)).isZero();
        assertThat(walletMapper.settle(user,BigDecimal.ONE,negative)).isZero();
        assertThat(walletMapper.settle(user,BigDecimal.ONE,BigDecimal.TWO)).isZero();
        assertThat(walletMapper.settle(user,BigDecimal.TWO,BigDecimal.ONE)).isZero();
        assertThat(walletService.get(user).getBalance()).isEqualByComparingTo("10");
        assertThat(walletService.get(user).getReserved()).isEqualByComparingTo("1");
    }

    @Test
    void grantAddsBalanceAndWritesLedger() {
        User user = userService.create("dave_" + System.nanoTime(), null);

        GrantResult result = walletService.grant(user.getId(), new BigDecimal("10"), "k-" + System.nanoTime(), "budget");

        assertThat(result.ledgerId()).isNotNull();
        assertThat(result.createdAt()).isNotNull();
        assertThat(result.balanceAfter()).isEqualByComparingTo("10");
        assertThat(walletService.get(user.getId()).getBalance()).isEqualByComparingTo("10");

        // R7: balance == sum of this user's ledger amounts
        List<LedgerEntry> entries = ledgerMapper.selectList(
                new LambdaQueryWrapper<LedgerEntry>().eq(LedgerEntry::getUserId, user.getId()));
        BigDecimal sum = entries.stream().map(LedgerEntry::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(sum).isEqualByComparingTo(walletService.get(user.getId()).getBalance());
    }

    @Test
    void sameIdempotencyKeyIsAppliedOnlyOnce() {
        User user = userService.create("erin_" + System.nanoTime(), null);
        String key = "k-" + System.nanoTime();
        walletService.grant(user.getId(), new BigDecimal("10"), key, null);

        assertThatThrownBy(() -> walletService.grant(user.getId(), new BigDecimal("10"), key, null))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getCode()).isEqualTo("DUPLICATE_IDEMPOTENCY_KEY"));

        assertThat(walletService.get(user.getId()).getBalance()).isEqualByComparingTo("10");   // still 10, not 20
    }

    @Test
    void nonPositiveAmountIsRejected() {
        User user = userService.create("fay_" + System.nanoTime(), null);

        assertThatThrownBy(() -> walletService.grant(user.getId(), new BigDecimal("-1"), "k-" + System.nanoTime(), null))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getCode()).isEqualTo("INVALID_AMOUNT"));
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)   // see note below
    void grantToUnknownWalletRollsBackTheLedgerRow() {
        String key = "k-" + System.nanoTime();

        assertThatThrownBy(() -> walletService.grant(999_999_999L, new BigDecimal("10"), key, null))
                .isInstanceOfSatisfying(BizException.class,
                        e -> assertThat(e.getCode()).isEqualTo("USER_NOT_FOUND"));

        // the ledger row inserted in step 2 must be gone: the whole transaction rolled back
        Long rows = ledgerMapper.selectCount(
                new LambdaQueryWrapper<LedgerEntry>().eq(LedgerEntry::getIdemKey, "grant:" + key));
        assertThat(rows).isZero();
    }

    @Test
    void ledgerIsNewestFirstAndPagedByCursor() {
        User user = userService.create("gus_" + System.nanoTime(), null);
        for (int i = 1; i <= 3; i++) {
            walletService.grant(user.getId(), new BigDecimal(i), "k-" + System.nanoTime() + "-" + i, "grant " + i);
        }

        List<LedgerEntry> firstPage = walletService.ledger(user.getId(), null, 2);
        assertThat(firstPage).hasSize(2);
        assertThat(firstPage.get(0).getAmount()).isEqualByComparingTo("3");     // 最新的在前
        assertThat(firstPage.get(1).getAmount()).isEqualByComparingTo("2");

        Long cursor = firstPage.get(1).getId();                                 // "比这条更早的"
        List<LedgerEntry> secondPage = walletService.ledger(user.getId(), cursor, 2);
        assertThat(secondPage).hasSize(1);
        assertThat(secondPage.get(0).getAmount()).isEqualByComparingTo("1");
    }
}
