package com.tokenhub.billing;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tokenhub.common.BizException;
import com.tokenhub.entity.RequestTicket;
import com.tokenhub.entity.User;
import com.tokenhub.entity.Wallet;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 故意不加 @Transactional：每个线程要自己提交，别的线程才看得见。
 * 连的是 tokenhub_test 库，跑完的数据留着，可以在 DataGrip 里看。
 */
@SpringBootTest
class ReservationServiceTest {

    @Autowired ReservationService reservationService;
    @Autowired UserService userService;
    @Autowired ApiKeyService apiKeyService;
    @Autowired WalletService walletService;
    @Autowired WalletMapper walletMapper;
    @Autowired RequestTicketMapper requestTicketMapper;

    record Member(Long userId, Long apiKeyId) {}

    /** 一个新成员：有一把 key，钱包里有指定余额。 */
    private Member memberWithBalance(String balance) {
        User user = userService.create("bill_" + System.nanoTime(), null);
        Long keyId = apiKeyService.create(user.getId(), "test").entity().getId();
        walletService.grant(user.getId(), new BigDecimal(balance), "seed-" + user.getId(), "test seed");
        return new Member(user.getId(), keyId);
    }

    private ReserveCommand cmd(Member m, String hold) {
        return new ReserveCommand(m.userId(), m.apiKeyId(), null, new BigDecimal(hold));
    }

    @Test
    void onlyTenOfTwoHundredReservationsSucceed() throws Exception {
        Member m = memberWithBalance("0.010000000000");                     // 只够 10 次

        int ok = Races.run(200, i -> {
            try {
                reservationService.reserve(cmd(m, "0.001"));
                return true;
            } catch (InsufficientCreditException expected) {
                return false;
            }
        });

        assertThat(ok).isEqualTo(10);
        Wallet w = walletMapper.selectById(m.userId());
        assertThat(w.getReserved()).isEqualByComparingTo("0.01");
        assertThat(w.getBalance().subtract(w.getReserved())).isGreaterThanOrEqualTo(BigDecimal.ZERO);
        assertThat(countByState(m, "RESERVED")).isEqualTo(10);
    }

    /** 反面教材：先 SELECT、Java 里判断、再 UPDATE 写新值。SELECT 不加锁，大家读到同一个旧值，稳定超扣。 */
    @Test
    void naiveReadCheckWriteOverReserves() throws Exception {
        Member m = memberWithBalance("0.010000000000");
        BigDecimal hold = new BigDecimal("0.001");

        int ok = Races.run(200, i -> {
            Wallet w = walletMapper.selectById(m.userId());                        // 快照读，不加锁
            if (w.getBalance().subtract(w.getReserved()).compareTo(hold) < 0) {    // 在 Java 里判断
                return false;
            }
            w.setReserved(w.getReserved().add(hold));                              // 用旧值算新值
            walletMapper.updateById(w);                                            // 盲写回去：丢失更新
            return true;
        });

        System.out.println("naive read-check-write: " + ok + " of 200 'succeeded' with credit for only 10");
        assertThat(ok).isGreaterThan(10);                                          // 超扣了
    }

    @Test
    void sameIdempotencyKeyConcurrentlyReservesOnce() throws Exception {
        Member m = memberWithBalance("1");
        String idem = "idem-" + System.nanoTime();
        AtomicInteger conflicts = new AtomicInteger();

        int ok = Races.run(20, i -> {
            try {
                reservationService.reserve(new ReserveCommand(m.userId(), m.apiKeyId(), idem, new BigDecimal("0.001")));
                return true;
            } catch (BizException e) {
                assertThat(e.getCode()).isEqualTo("DUPLICATE_IDEMPOTENCY_KEY");
                conflicts.incrementAndGet();
                return false;
            }
        });

        assertThat(ok).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(19);
        assertThat(walletMapper.selectById(m.userId()).getReserved()).isEqualByComparingTo("0.001");
    }

    /**
     * 同一个键，好几个请求同时来，钱又不够。第一个插进去了，后面的都在等它；它回滚的一瞬间，等着的几个会互相卡住（死锁），
     * 数据库只好杀掉一个。被杀的重来一次就好，不能让成员看到 500。这里只认"余额不够"，别的异常都算测试没过。
     */
    @Test
    void theSameKeyAtOnceWithTooLittleMoneyIsJustRefused() throws Exception {
        Member m = memberWithBalance("0.001");
        for (int round = 0; round < 10; round++) {
            String idem = "poor-" + System.nanoTime();
            int ok = Races.run(10, i -> {
                try {
                    reservationService.reserve(new ReserveCommand(m.userId(), m.apiKeyId(), idem, new BigDecimal("0.002")));
                    return true;
                } catch (InsufficientCreditException expected) {
                    return false;
                }
            });
            assertThat(ok).isZero();
        }
        assertThat(countByState(m, "RESERVED")).isZero();
        assertThat(walletMapper.selectById(m.userId()).getReserved()).isEqualByComparingTo("0");
    }

    @Test
    void insufficientCreditLeavesNoTicketBehind() {
        Member m = memberWithBalance("0.001");

        assertThatThrownBy(() -> reservationService.reserve(cmd(m, "0.002")))
                .isInstanceOf(InsufficientCreditException.class);

        assertThat(countByState(m, "RESERVED")).isZero();                        // ① 插的单随事务回滚消失
        assertThat(walletMapper.selectById(m.userId()).getReserved()).isEqualByComparingTo("0");
    }

    @Test
    void holdsOutsideTheExactDecimalRangeAreRejectedBeforeCreatingAnOrder() {
        Member m = memberWithBalance("1");
        for(String hold:java.util.List.of("1000000000000","0.0000000000001")) {
            assertThatThrownBy(() -> reservationService.reserve(cmd(m, hold)))
                    .isInstanceOfSatisfying(com.tokenhub.common.BizException.class,
                            e -> assertThat(e.getCode()).isEqualTo("HOLD_OUT_OF_RANGE"));
        }
        assertThat(countByState(m, "RESERVED")).isZero();
        assertThat(walletMapper.selectById(m.userId()).getReserved()).isZero();
    }

    private long countByState(Member m, String state) {
        return requestTicketMapper.selectCount(new LambdaQueryWrapper<RequestTicket>()
                .eq(RequestTicket::getUserId, m.userId())
                .eq(RequestTicket::getState, state));
    }
}
