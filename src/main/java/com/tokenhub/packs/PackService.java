package com.tokenhub.packs;

import com.tokenhub.common.BizException;
import com.tokenhub.common.Ulid;
import com.tokenhub.entity.LedgerEntry;
import com.tokenhub.mapper.LedgerMapper;
import com.tokenhub.mapper.WalletMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import com.tokenhub.redis.PackagedLua;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.util.*;

@Service
@Slf4j
@RequiredArgsConstructor
public class PackService {
    private final JdbcTemplate db;
    private final WalletMapper wallets;
    private final LedgerMapper ledger;
    private final StringRedisTemplate redis;
    private static final DefaultRedisScript<Long> GATE = PackagedLua.load("lua/pack.lua", Long.class);
    private static final DefaultRedisScript<Long> FINISH = PackagedLua.load("lua/pack_finish.lua", Long.class);

    record Pass(long sale, long user, String token) {
        List<String> keys() {
            String base = "tokenhub:pack:{" + sale + "}";
            return List.of(base, base + ":winners");
        }
        String member() { return "u" + user; }
    }

    enum Outcome { COMMITTED, DUPLICATE, FAILED }

    static final class PreviousWinner extends BizException {
        PreviousWinner() {
            super(org.springframework.http.HttpStatus.CONFLICT, "PACK_UNAVAILABLE", "已经参与，请刷新活动查看订单");
        }
    }

    public void launch(String title, BigDecimal credit, int stock, int delay, int duration) {
        db.update("""
            insert into pack_sales(title, credit, stock, remaining, starts_at, ends_at)
            values(?,?,?,?,now(3)+interval ? second,now(3)+interval ? second)
            """,title,credit,stock,stock,delay,delay+duration);
    }

    public List<Map<String,Object>> list(long user) {
        return db.queryForList("""
            select s.id, s.title, cast(s.credit as char) credit, s.stock, s.remaining,
                timestampdiff(microsecond,now(3),s.starts_at) div 1000 startsIn,
                timestampdiff(microsecond,now(3),s.ends_at) div 1000 endsIn,
                o.id orderId, o.credited_at is not null credited
            from pack_sales s left join pack_orders o on o.sale_id=s.id and o.user_id=?
            order by s.id desc limit 100
            """,user);
    }

    // Outside the transaction: a slow Redis must not hold database connections.
    public Pass admit(long sale, long user) {
        var pass = new Pass(sale,user,Ulid.next());
        try {
            Long n = redis.execute(GATE,pass.keys(),pass.member(),pass.token());
            if (Long.valueOf(-1).equals(n)) {
                var stock = db.queryForList("""
                    select remaining from pack_sales where id=? and starts_at<=now(3) and ends_at>now(3)
                    """,Integer.class,sale);
                if (stock.isEmpty()) throw unavailable();
                n = redis.execute(GATE,pass.keys(),pass.member(),pass.token(),stock.getFirst().toString());
            }
            if (!Long.valueOf(1).equals(n)) throw unavailable();
            return pass;
        } catch (DataAccessException e) {
            throw BizException.serviceUnavailable("PACK_BUSY","抢购暂不可用，请稍后再试");
        }
    }

    // The caller invokes this after the transactional proxy returns, including on rollback.
    void finish(Pass pass, Outcome outcome) {
        try {
            redis.execute(FINISH,pass.keys(),pass.member(),pass.token(),outcome.name());
        } catch (DataAccessException unavailable) {
            // MySQL is authoritative. An unreturned permit expires with the two-second gate.
            log.warn("Pack admission cache unavailable for sale {} after {}",pass.sale(),outcome);
        }
    }

    @Transactional
    public String claim(long sale, long user) {
        String order = Ulid.next();
        if (db.update("""
            update pack_sales set remaining=remaining-1 where id=? and remaining>0
              and starts_at<=now(3) and ends_at>now(3)
            """,sale)!=1) throw unavailable();
        try {
            // NOW(3) on the UPDATE may precede waiting for the sale lock. Recheck at order creation.
            if (db.update("""
                insert into pack_orders(id,sale_id,user_id)
                select ?,s.id,u.id from pack_sales s
                  join users u on u.id=? and u.status='ACTIVE'
                  join user_wallets w on w.user_id=u.id and w.balance<=999999999999.999999999999-s.credit
                where s.id=? and s.starts_at<=now(3) and s.ends_at>now(3)
                """,order,user,sale)!=1) throw unavailable();
        } catch (DuplicateKeyException duplicate) {
            // Only cache a verified sale/user duplicate, never an unrelated primary-key collision.
            if (db.queryForObject("select count(*) from pack_orders where sale_id=? and user_id=?",
                    Integer.class,sale,user)==1) throw new PreviousWinner();
            throw duplicate;
        }
        return order;
    }

    private BizException unavailable() {
        return BizException.conflict("PACK_UNAVAILABLE","未抢到或已经参与，请刷新活动查看订单");
    }

    // Kafka is at-least-once. This transaction is the one place where credit is issued.
    @Transactional
    public boolean deliver(String id) {
        if (db.update("update pack_orders set credited_at=now(3) where id=? and credited_at is null",id)!=1)
            return false;
        var order = db.queryForMap("""
            select o.user_id,s.title,s.credit from pack_orders o join pack_sales s on s.id=o.sale_id
            where o.id=?
            """,id);
        long user = ((Number)order.get("user_id")).longValue();
        var amount = (BigDecimal)order.get("credit");
        var entry = new LedgerEntry();
        entry.setUserId(user);
        entry.setEntryType("GRANT");
        entry.setIdemKey("pack:"+id);
        entry.setAmount(amount);
        entry.setNote("限时额度包 · "+order.get("title"));
        ledger.insert(entry);
        if (wallets.addBalance(user,amount)!=1) {
            throw new IllegalStateException(wallets.selectById(user)==null ? "missing wallet" : "wallet limit exceeded");
        }
        return true;
    }

    public List<Map<String,Object>> audit() {
        return db.queryForList("""
            select s.id,s.title,s.stock,s.remaining,count(o.id) claimed,
                count(o.id)-count(o.credited_at) pending,count(o.credited_at) credited,
                s.stock-s.remaining<>count(o.id) inventoryMismatch,
                coalesce(max(case when o.credited_at is null then timestampdiff(second,o.created_at,now(3)) end),0) oldestPendingSeconds,
                count(case when o.credited_at is null and o.sends>=2 then 1 end) retrying,
                coalesce(max(o.sends),0) maxSends,
                sum(case when o.credited_at is not null and
                  (l.id is null or l.entry_type<>'GRANT' or l.user_id<>o.user_id or l.amount<>s.credit) then 1
                  when o.credited_at is null and l.id is not null then 1 else 0 end) badLedger
            from pack_sales s left join pack_orders o on o.sale_id=s.id
            left join wallet_ledger l on l.idem_key=concat('pack:',o.id)
            group by s.id order by s.id desc limit 100
            """);
    }
}
