package com.tokenhub.payment;

import com.tokenhub.common.BizException;
import com.tokenhub.common.Ulid;
import com.tokenhub.entity.LedgerEntry;
import com.tokenhub.mapper.LedgerMapper;
import com.tokenhub.mapper.WalletMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** The caller supplies a trusted notification, never a member's claim of having paid. */
@Service
@RequiredArgsConstructor
class PaymentService {
    private final JdbcTemplate db;
    private final WalletMapper wallets;
    private final LedgerMapper ledger;

    record Order(String orderId, String product, String amountMinor, String currency,
                 String credit, String state) {}
    record Notice(String eventId, String orderId, String paymentRef, String kind,
                  String amountMinor, String currency) {}
    record Receipt(String orderId, String state, boolean replayed, boolean changed) {}
    private record Locked(Order order, long userId, String paymentRef) {}

    private static final String SELECT = """
            select order_id,product,amount_minor,currency,credit,state,user_id,payment_ref
            from payment_orders where
            """;
    private static final String ID = "[A-Za-z0-9_-]{1,64}";

    private Locked read(String condition, Object... args) {
        return db.query(SELECT + condition, (rs,n) -> new Locked(new Order(rs.getString(1),
                rs.getString(2), rs.getString(3), rs.getString(4), rs.getBigDecimal(5).toPlainString(),
                rs.getString(6)), rs.getLong(7), rs.getString(8)), args)
                .stream().findFirst().orElseThrow(() -> BizException.notFound("PAYMENT_NOT_FOUND","未找到支付订单"));
    }

    @Transactional
    public Order create(long user, String product, String key) {
        if (key == null || !key.matches(ID)) throw invalid();
        int cents = switch (product == null ? "" : product) {
            case "CREDIT_10" -> 1000;
            case "CREDIT_50" -> 5000;
            default -> throw invalid();
        };
        // Only the owner and key can select a previous order. Amounts come from the server.
        db.update("""
            insert into payment_orders(order_id,user_id,idem_key,product,amount_minor,currency,credit)
            values (?,?,?,?,?,'CNY',?) on duplicate key update order_id=order_id
            """, Ulid.next(), user, key, product, cents, BigDecimal.valueOf(cents,2));
        Order order = read("user_id=? and idem_key=? for update",user,key).order();
        if (!order.product().equals(product)) throw conflict();
        return order;
    }

    public Order get(long user, String id) {
        return read("user_id=? and order_id=?",user,id).order();
    }

    public List<Map<String,Object>> history(String id) {
        return db.queryForList("""
            select event_id eventId, payment_ref paymentRef, kind, amount_minor amountMinor,
                   currency,actor_id actorId,prior_state priorState,result_state resultState,created_at createdAt
            from payment_events where order_id=? order by created_at desc,event_id desc limit 100
            """,id);
    }

    @Transactional
    public Receipt acceptVerified(Notice e, long operator) {
        if (e.eventId()==null || !e.eventId().matches(ID) || e.orderId()==null ||
            !e.orderId().matches("[A-Z0-9]{26}") || e.paymentRef()==null || !e.paymentRef().matches(ID) ||
            e.kind()==null || !List.of("PAID","REFUNDED","RETRY_REFUND").contains(e.kind())) throw invalid();
        Locked row = read("order_id=? for update", e.orderId());
        Order order = row.order();
        if (!order.amountMinor().equals(e.amountMinor()) || !order.currency().equals(e.currency()))
            throw BizException.conflict("PAYMENT_MISMATCH", "通知金额或币种与下单快照不符");
        if (row.paymentRef()!=null && !row.paymentRef().equals(e.paymentRef())) throw conflict();

        // This inserts a new fact or locks the existing event. An identical replay observes the latest state.
        db.update("""
            insert into payment_events(event_id,order_id,payment_ref,kind,amount_minor,currency,actor_id,prior_state)
            values (?,?,?,?,?,?,?,?) on duplicate key update event_id=event_id
            """,e.eventId(),e.orderId(),e.paymentRef(),e.kind(),Integer.valueOf(e.amountMinor()),
            e.currency(),operator,order.state());
        var fact=db.queryForMap("""
            select order_id,payment_ref,kind,result_state from payment_events where event_id=? for update
            """,e.eventId());
        if (!e.orderId().equals(fact.get("order_id")) || !e.paymentRef().equals(fact.get("payment_ref"))
                || !e.kind().equals(fact.get("kind"))) throw conflict();
        if (fact.get("result_state")!=null) return new Receipt(e.orderId(),order.state(),true,false);

        if (row.paymentRef()==null) {
            try {
                db.update("update payment_orders set payment_ref=?,state=? where order_id=?",
                        e.paymentRef(), switch(e.kind()) {
                            case "PAID" -> "PAID";
                            case "REFUNDED" -> "REFUND_FIRST";
                            default -> throw conflict();
                        }, e.orderId());
            } catch (DuplicateKeyException duplicate) {
                throw conflict(); // One merchant payment cannot fund two orders.
            }
        }
        String next = advance(row,e.kind(),operator);
        db.update("update payment_orders set state=? where order_id=?", next,e.orderId());
        db.update("update payment_events set result_state=? where event_id=?", next,e.eventId());
        return new Receipt(e.orderId(),next,false,!next.equals(order.state()));
    }

    private String advance(Locked row, String kind, long operator) {
        Order order = row.order();
        BigDecimal amount = new BigDecimal(order.credit());
        if ("PAID".equals(kind)) {
            if ("REFUND_FIRST".equals(order.state())) {
                // Refund already confirmed. Keep both ledger entries, never expose temporary credit.
                post(row,operator,amount);
                post(row,operator,amount.negate());
                return "REFUNDED";
            }
            if (!"OPEN".equals(order.state())) return order.state();
            if (wallets.addBalance(row.userId(),amount)!=1)
                throw BizException.conflict("WALLET_LIMIT","钱包不存在或余额超过上限");
            post(row,operator,amount);
            return "PAID";
        }
        if ("RETRY_REFUND".equals(kind)) {
            if ("REFUNDED".equals(order.state())) return order.state();
            if (!"REFUND_PENDING".equals(order.state())) throw conflict();
        } else {
            if ("OPEN".equals(order.state())) return "REFUND_FIRST";
            if (!"PAID".equals(order.state())) return order.state();
        }
        // Simulated provider refund has already succeeded. Only reverse freely available credit.
        if (db.update("""
                update user_wallets set balance=balance-?
                 where user_id=? and balance-reserved>=?
                """,amount,row.userId(),amount)!=1) return "REFUND_PENDING";
        post(row,operator,amount.negate());
        return "REFUNDED";
    }

    private void post(Locked row, long operator, BigDecimal signed) {
        boolean refund=signed.signum()<0;
        // Keep the existing wallet service's MyBatis session coherent when called in the same transaction.
        LedgerEntry entry=new LedgerEntry();
        entry.setUserId(row.userId());
        entry.setEntryType(refund?"REFUND":"PAYMENT");
        entry.setAmount(signed);
        entry.setIdemKey((refund?"refund:":"payment:")+row.order().orderId());
        entry.setNote(refund?"沙箱整单退款冲正":"沙箱支付到账");
        entry.setCreatedBy(operator);
        ledger.insert(entry);
    }

    private BizException invalid() {
        return BizException.badRequest("INVALID_PAYMENT","不支持的套餐、支付标识或通知类型");
    }

    private BizException conflict() {
        return BizException.conflict("PAYMENT_CONFLICT","订单、支付号或事件号冲突，请核对原记录");
    }
}
