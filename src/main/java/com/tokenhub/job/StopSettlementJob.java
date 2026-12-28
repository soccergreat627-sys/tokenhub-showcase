package com.tokenhub.job;

import com.tokenhub.billing.StopSettlements;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** MySQL is the durable work queue. No ephemeral notification is needed after a restart. */
@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="tokenhub.jobs", matchIfMissing=true)
@RequiredArgsConstructor
@Slf4j
public class StopSettlementJob {
    private final JdbcTemplate db;
    private final StopSettlements orders;

    @Scheduled(fixedDelay = 1000)
    public void sweep() {
        for (String id : db.queryForList("""
            select r.request_id from requests r join stop_settlements s on r.request_id=s.request_id
             where r.state='IN_FLIGHT' and r.state_reason='AWAITING_USAGE'
               and (r.settle_by<=now(3) or s.evidence is not null)
             order by r.settle_by,r.request_id limit 64
            """,String.class)) {
            try {
                orders.resolve(id);
            } catch (RuntimeException e) {
                log.warn("Deferred stop {} will retry ({})",id,e.getClass().getSimpleName());
            }
        }
    }
}
