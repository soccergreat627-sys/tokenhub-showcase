package com.tokenhub.payment;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** Called in the same repeatable-read transaction as wallet balances and open holds. */
@Component
@RequiredArgsConstructor
public class PaymentAudit {
    private final JdbcTemplate db;

    public List<Map<String,Object>> mismatches(Long user) {
        return db.queryForList("""
            select o.order_id orderId, o.user_id userId, o.state, o.credit amount
            from payment_orders o
            left join wallet_ledger p on p.idem_key=concat('payment:',o.order_id)
            left join wallet_ledger r on r.idem_key=concat('refund:',o.order_id)
            where (? is null or o.user_id=?)
              and ((o.state in ('PAID','REFUND_PENDING','REFUNDED'))<>(p.id is not null)
                or (o.state='REFUNDED')<>(r.id is not null)
                or (p.id is not null and (p.entry_type<>'PAYMENT' or p.amount<>o.credit or p.user_id<>o.user_id))
                or (r.id is not null and (r.entry_type<>'REFUND' or r.amount<>-o.credit or r.user_id<>o.user_id))
                or (o.state in ('PAID','REFUND_PENDING','REFUNDED'))<>exists(
                     select 1 from payment_events e where e.order_id=o.order_id and e.kind='PAID')
                or (o.state in ('REFUND_FIRST','REFUND_PENDING','REFUNDED'))<>exists(
                     select 1 from payment_events e where e.order_id=o.order_id and e.kind='REFUNDED')
                or exists(select 1 from payment_events e where e.order_id=o.order_id
                       and (e.amount_minor<>o.amount_minor or e.currency<>o.currency
                            or not(e.payment_ref<=>o.payment_ref) or e.result_state is null)))
            union all
            select l.idem_key, l.user_id, 'UNMATCHED', l.amount
            from wallet_ledger l left join payment_orders o on o.user_id=l.user_id and
                l.idem_key=concat(if(l.entry_type='PAYMENT','payment:','refund:'),o.order_id)
            where l.entry_type in ('PAYMENT','REFUND') and o.order_id is null
              and (? is null or l.user_id=?) limit 101
            """,user,user,user,user);
    }

    public List<Map<String,Object>> pending(Long user) {
        return db.queryForList("""
            select order_id orderId,user_id userId,state,credit amount,updated_at updatedAt
            from payment_orders where state in ('REFUND_PENDING','REFUND_FIRST') and (? is null or user_id=?)
            order by updated_at limit 101
            """,user,user);
    }
}
