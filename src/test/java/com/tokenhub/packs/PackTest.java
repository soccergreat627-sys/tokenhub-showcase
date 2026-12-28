package com.tokenhub.packs;

import com.tokenhub.common.*;
import com.tokenhub.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.IntStream;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
class PackTest {
    @Autowired PackService service;
    @Autowired UserService users;
    @Autowired ConsoleSessions sessions;
    @Autowired JdbcTemplate db;
    @Autowired ProviderSecrets secrets;
    @Autowired PackController controller;
    @Autowired StringRedisTemplate redis;

    long launch(int stock,int delay) {
        String name=Ulid.next();
        service.launch(name,new BigDecimal("2.5"),stock,delay,300);
        return db.queryForObject("select id from pack_sales where title=?",Long.class,name);
    }

    long member() { return users.create("u"+Ulid.next(),"MEMBER").getId(); }

    @Test void noOversellEvenWhenRedisIsBypassed() throws Exception {
        long sale=launch(5,0);
        var ids=IntStream.range(0,20).mapToObj(i->member()).toList();
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks=ids.stream().map(id->executor.submit(()->{
                try { return service.claim(sale,id); }
                catch (BizException e) { assertThat(e.getCode()).isEqualTo("PACK_UNAVAILABLE"); return null; }
            })).toList();
            List<String> won=new ArrayList<>();
            for(var task:tasks) { var id=task.get(); if(id!=null) won.add(id); }
            assertThat(won).hasSize(5);
            for(String id:won) {
                var deliveries=IntStream.range(0,8).mapToObj(i->executor.submit(()->service.deliver(id))).toList();
                int n=0;
                for(var task:deliveries) if(task.get()) n++;
                assertThat(n).isOne();
                assertThat(db.queryForObject("select amount from wallet_ledger where idem_key=?",BigDecimal.class,"pack:"+id))
                    .isEqualByComparingTo("2.5");
            }
        }
    }

    @Test void priorBuyerDoesNotUseLastSlot() {
        long sale=launch(2,0), first=member(), second=member();
        try {
            AuthContext.set(new Principal(first,"MEMBER",1L));
            controller.claim(sale);
            assertThatThrownBy(()->controller.claim(sale)).isInstanceOf(BizException.class);
            assertThatThrownBy(()->service.claim(sale,first)).isInstanceOf(BizException.class);
            AuthContext.set(new Principal(second,"MEMBER",2L));
            controller.claim(sale);
            assertThat(db.queryForObject("select remaining from pack_sales where id=?",Integer.class,sale)).isZero();
        } finally { AuthContext.clear(); }
    }

    @Test void cacheLossAndRepeatBuyerDoNotHideTheLastUnit() {
        long sale=launch(2,0), first=member(), second=member();
        String gate="tokenhub:pack:{"+sale+"}";
        try {
            AuthContext.set(new Principal(first,"MEMBER",1L));
            controller.claim(sale);
            redis.delete(List.of(gate,gate+":winners")); // Redis restart after order commit
            assertThatThrownBy(()->controller.claim(sale)).isInstanceOf(PackService.PreviousWinner.class);
            assertThat(redis.opsForSet().isMember(gate+":winners","u"+first)).isTrue();
            assertThat(redis.opsForHash().get(gate,"left")).isEqualTo("1");
            AuthContext.set(new Principal(second,"MEMBER",2L));
            controller.claim(sale);
            assertThat(db.queryForObject("select remaining from pack_sales where id=?",Integer.class,sale)).isZero();
        } finally { AuthContext.clear(); }
    }

    @Test void rollbackOnlyReturnsItsOwnSlotOnce() {
        long sale=launch(1,0), user=member();
        var old=service.admit(sale,user);
        String gate=old.keys().getFirst();
        redis.delete(gate); // simulate window expiry, without sleeping
        var current=service.admit(sale,user);
        service.finish(old,PackService.Outcome.FAILED);
        assertThat(redis.opsForHash().get(gate,"left")).isEqualTo("0");
        assertThat(redis.opsForHash().get(gate,current.member())).isEqualTo(current.token());
        service.finish(current,PackService.Outcome.FAILED);
        service.finish(current,PackService.Outcome.FAILED);
        assertThat(redis.opsForHash().get(gate,"left")).isEqualTo("1");
    }

    @Test void disabledAccountDoesNotConsumeInventoryOrAdmission() {
        long sale=launch(1,0), first=member(), second=member();
        db.update("update users set status='DISABLED' where id=?",first);
        try {
            AuthContext.set(new Principal(first,"MEMBER",1L));
            assertThatThrownBy(()->controller.claim(sale)).isInstanceOf(BizException.class);
            assertThat(db.queryForObject("select remaining from pack_sales where id=?",Integer.class,sale)).isOne();
            AuthContext.set(new Principal(second,"MEMBER",2L));
            controller.claim(sale);
            assertThat(db.queryForObject("select user_id from pack_orders where sale_id=?",Long.class,sale)).isEqualTo(second);
        } finally { AuthContext.clear(); }
    }

    @Test void noEarlyOrdersAndNoCreditWithoutWallet() {
        long future=launch(2,60);
        assertThatThrownBy(()->service.admit(future,100)).isInstanceOf(BizException.class);
        assertThatThrownBy(()->service.claim(future,100)).isInstanceOf(BizException.class);
        long sale=launch(1,0);
        long user=member();
        assertThatThrownBy(()->service.claim(sale,-1)).isInstanceOf(BizException.class);
        String order=service.claim(sale,user);
        db.update("delete from user_wallets where user_id=?",user);
        try {
            assertThatThrownBy(()->service.deliver(order)).isInstanceOf(IllegalStateException.class);
            assertThat(db.queryForObject("select count(credited_at) from pack_orders where id=?",Integer.class,order)).isZero();
            assertThat(db.queryForObject("select count(*) from wallet_ledger where idem_key=?",Integer.class,"pack:"+order)).isZero();
        } finally {
            db.update("insert into user_wallets(user_id) values(?)",user);
        }
        assertThat(service.deliver(order)).isTrue();
        assertThat(service.deliver(order)).isFalse();
    }

    Map<String,Object> audit(long sale) {
        return service.audit().stream().filter(row -> ((Number)row.get("id")).longValue()==sale)
                .findFirst().orElseThrow();
    }

    @Test void publisherLeaseIsExclusiveAndPendingWorkSurvivesRetries() throws Exception {
        long sale=launch(1,0);
        String order=service.claim(sale,member());
        // Direct lease tests do not launch Kafka producers or consumers.
        var publisher = new PackWorker(db,service,"unused","test");
        try (var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var leases=IntStream.range(0,8).mapToObj(i->executor.submit(()->publisher.lease(order))).toList();
            int accepted=0;
            for(var lease:leases) if(lease.get()) accepted++;
            assertThat(accepted).isOne();
            db.update("update pack_orders set next_send=now(3),sends=50 where id=?",order);
            assertThat(publisher.lease(order)).isTrue();
            assertThat(db.queryForObject("select timestampdiff(second,now(3),next_send) from pack_orders where id=?",
                    Integer.class,order)).isBetween(100,120);
            assertThat(((Number)audit(sale).get("retrying")).intValue()).isOne();
            assertThat(service.deliver(order)).isTrue();
            db.update("update pack_orders set next_send=now(3) where id=?",order);
            assertThat(publisher.lease(order)).isFalse();
            assertThat(((Number)audit(sale).get("retrying")).intValue()).isZero();
        } finally { publisher.stop(); }
    }

    @Test void walletOverflowRollsBackAndAuditCatchesWrongEntryType() {
        long sale=launch(1,0), user=member();
        String order=service.claim(sale,user);
        db.update("update user_wallets set balance=999999999999.999999999999 where user_id=?",user);
        try {
            assertThatThrownBy(()->service.deliver(order)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("wallet limit");
            assertThat(db.queryForObject("select count(*) from wallet_ledger where idem_key=?",Integer.class,"pack:"+order)).isZero();
            assertThat(((Number)audit(sale).get("pending")).intValue()).isOne();
        } finally {
            db.update("update user_wallets set balance=0 where user_id=?",user);
        }
        assertThat(service.deliver(order)).isTrue();
        db.update("update wallet_ledger set entry_type='OTHER' where idem_key=?","pack:"+order);
        try {
            assertThat(((Number)audit(sale).get("badLedger")).intValue()).isOne();
        } finally {
            db.update("update wallet_ledger set entry_type='GRANT' where idem_key=?","pack:"+order);
        }
        assertThat(((Number)audit(sale).get("badLedger")).intValue()).isZero();
    }

    @Test void fullWalletCannotTieUpStockAtClaimTime() {
        long sale=launch(1,0), full=member(), other=member();
        db.update("update user_wallets set balance=999999999999.999999999999 where user_id=?",full);
        try {
            AuthContext.set(new Principal(full,"MEMBER",1L));
            assertThatThrownBy(()->controller.claim(sale)).isInstanceOf(BizException.class);
            assertThat(db.queryForObject("select remaining from pack_sales where id=?",Integer.class,sale)).isOne();
            AuthContext.set(new Principal(other,"MEMBER",2L));
            assertThat(service.deliver(controller.claim(sale).get("orderId"))).isTrue();
            assertThat(((Number)audit(sale).get("credited")).intValue()).isOne();
        } finally {
            AuthContext.clear();
            db.update("update user_wallets set balance=0 where user_id=?",full);
        }
    }

    @Test void rotatingPasswordInvalidatesSession() {
        var user=users.create("m"+Ulid.next(),"MEMBER");
        String pass=Ulid.next();
        sessions.setPassword(user.getId(),pass);
        assertThatThrownBy(()->sessions.login(user.getUsername(),pass+"x")).isInstanceOf(BizException.class);
        String token=sessions.login(user.getUsername(),pass).token();
        assertThat(sessions.verify(token).userId()).isEqualTo(user.getId());
        sessions.setPassword(user.getId(),Ulid.next());
        assertThat(sessions.verify(token)).isNull();
    }

    @Autowired com.tokenhub.billing.ReservationService reservations;
    @Autowired com.tokenhub.billing.SettlementService settlement;

    @Test void idempotencyIsCaseSensitiveAndFailureAllowsRetry() {
        long who=member();
        String base=Ulid.next();
        var cmd=new com.tokenhub.billing.ReserveCommand(who,who,base,BigDecimal.ZERO);
        var ticket=reservations.reserve(cmd);
        assertThatThrownBy(()->reservations.reserve(cmd))
            .isInstanceOfSatisfying(com.tokenhub.billing.ReservationService.DuplicateRequest.class,
                e->assertThat(e.original).isEqualTo(ticket.getRequestId()));
        var other=reservations.reserve(new com.tokenhub.billing.ReserveCommand(who,who,
            base.toLowerCase(Locale.ROOT),BigDecimal.ZERO));
        settlement.release(other.getRequestId(),"TEST");
        settlement.release(ticket.getRequestId(),"TEST");
        var retried=reservations.reserve(cmd);
        assertThat(retried.getRequestId()).isNotEqualTo(ticket.getRequestId());
        settlement.release(retried.getRequestId(),"TEST");
    }

    @Test void newSecretsAreSealedAndLegacyProvidersStillWork() {
        String secret=Ulid.next(),sealed=secrets.seal(secret);
        assertThat(sealed).doesNotContain(secret).isNotEqualTo(secrets.seal(secret));
        assertThat(secrets.open(sealed)).isEqualTo(secret);
        assertThat(secrets.open(secret)).isEqualTo(secret);
    }
}
