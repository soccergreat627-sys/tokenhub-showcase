package com.tokenhub.billing;

import com.tokenhub.common.Ulid;
import com.tokenhub.service.*;
import com.tokenhub.support.Races;
import com.tokenhub.upstream.AttemptRecorder;
import com.tokenhub.upstream.RouteSelector;
import com.tokenhub.upstream.UpstreamCaller;
import com.tokenhub.upstream.UpstreamStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Real independent commits to tokenhub_test. Only the terminated supplier stream is simulated.
 * 32 concurrent stages, two workers per audit or minute, then two resolvers per order. */
@SpringBootTest
class ProviderStopRaceTest {
    private static final String GLM="glm-4-flashx-250414";
    private static final int N=16;
    private static final JsonMapper JSON=new JsonMapper();
    @Autowired JdbcTemplate db;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ModelCatalogService models;
    @Autowired UserService users;
    @Autowired ApiKeyService keys;
    @Autowired WalletService wallets;
    @Autowired ReservationService reservations;
    @Autowired AttemptRecorder recorder;
    @Autowired BailianAudit audits;
    @Autowired StopSettlements stops;
    @Autowired ReconciliationService reconciliation;

    private record Lane(long user,long key,long model,long price,RouteSelector.Selected route) {
        long provider() {return route.provider().getId();}
    }

    private Lane lane(String modelName) {
        String tag="race_"+Ulid.next();
        long user=users.create(tag,null).getId();
        long key=keys.create(user,"race").entity().getId();
        wallets.grant(user,BigDecimal.ONE,"race-"+user,null);
        long model=models.createModel(tag,96).getId();
        long pricing=models.addPricing(model,BigDecimal.ONE,BigDecimal.TWO).getId();
        var channel=models.createProvider(tag,"http://localhost",null);
        var price=new BigDecimal("0.1");
        var route=models.addRoute(model,channel.getId(),modelName,10,price,price);
        return new Lane(user,key,model,pricing,new RouteSelector.Selected(route,channel));
    }

    private UpstreamCaller.Opened prepare(Lane lane,int max,String response,UpstreamStream disconnected) {
        String rid=reservations.reserve(new ReserveCommand(lane.user(),lane.key(),null,new BigDecimal("0.01"),
                lane.model(),lane.price(),128,max,true)).getRequestId();
        var attempt=recorder.prepare(rid,1,lane.route());
        attempt.setProviderResponseId(response);
        db.update("""
            update requests set state_reason='STOPPING',first_content_at=now(3),stop_at=now(3)
             where request_id=?
            """,rid);
        return new UpstreamCaller.Opened(disconnected,lane.route(),attempt);
    }

    private ObjectNode evidence(Lane lane,String uuid,int output) {
        var item=JSON.createObjectNode().put("providerId",lane.provider()).put("request_id",uuid)
                .put("model","qwen-flash").put("status_code","200");
        item.putObject("usage").put("input_tokens",31).put("output_tokens",output)
                .put("total_tokens",31+output).putObject("prompt_tokens_details").put("cached_tokens",4);
        return item;
    }

    @Test void doubleSubmitAndResolveThirtyTwoStopsWithoutChargingAnySimulatedResidual() throws Exception {
        Lane qwen=lane("qwen-flash"),glm=lane(GLM);
        var disconnected=mock(UpstreamStream.class);
        var orders=new ArrayList<UpstreamCaller.Opened>();
        var logs=new ArrayList<ObjectNode>();
        var messages=JSON.createArrayNode();
        messages.addObject().put("role","user").put("content","List the integers from 1 to 100 separated by spaces. No introduction.");
        var bpe=GlmTokenizer.estimate(messages,"1");
        assertThat(bpe).isEqualTo(new GlmTokenizer.Estimate(21,1));
        for (int i=0;i<N;i++) {
            String uuid=UUID.randomUUID().toString();
            orders.add(prepare(qwen,96,i%2==0 ? uuid : "chatcmpl-"+uuid,disconnected));
            orders.add(prepare(glm,i%2==0 ? 8 : 24,Ulid.next(),disconnected));
            logs.add(evidence(qwen,uuid,8+i));
        }
        assertThat(Races.run(orders.size(),i->i%2==0
                ? stops.stage(orders.get(i),1,15,1,null,false)
                : stops.stage(orders.get(i),1,bpe.input(),bpe.output(),null,true))).isEqualTo(32);
        assertThat(audits.pending(qwen.provider())).hasSize(N);
        db.update("""
            update stop_settlements s join requests r on r.request_id=s.request_id
               set s.cached_input_price=0.25 where r.user_id=?
            """,qwen.user());

        // Fit these 16 GLM calls in one closed minute. No waiting on wall clock or upstream traffic.
        long minute=db.queryForObject("select floor(unix_timestamp()/60)*60-180",Long.class);
        db.update("""
            update upstream_attempts a join requests r on a.request_id=r.request_id
               set a.started_at=from_unixtime(?),r.first_content_at=from_unixtime(?),
                   r.stop_at=from_unixtime(?),a.ended_at=from_unixtime(?)
             where a.provider_id=? and r.user_id=?
            """,minute,minute+1,minute+2,minute+3,glm.provider(),glm.user());
        var minutes=new GlmMinute(db,String.valueOf(glm.provider()));
        // A dynamic test provider cannot be on the application's static allowlist; supply the
        // same transaction boundary as the real @Transactional GlmMinute.submit proxy.
        var tx=new TransactionTemplate(transactions);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        var bill=new GlmMinute.Bill(glm.provider(),GLM,minute,N,560,"0.000056",true,true);
        int fresh=Races.run(2*(N+1),i->{
            if (i<2) return tx.execute(status->!minutes.submit(bill,glm.user()).replayed());
            return !audits.submit(logs.get((i-2)/2),qwen.user()).replayed();
        });
        assertThat(fresh).isEqualTo(N+1);
        assertThat(audits.pending(qwen.provider())).isEmpty();
        var report=minutes.report(glm.provider(),minute);
        assertThat(report.mode()).isEqualTo("SIMULATION");
        assertThat(report.residual()).isEqualTo(208);
        assertThat(report.unallocated()).isZero();
        assertThat(report.allocations()).hasSize(N).allSatisfy(row->{
            assertThat(row.get("walletCharge")).isNull();
            assertThat(row.get("equalExtra")).isEqualTo(13);
            assertThat(row.get("cappedExtra")).isEqualTo(row.get("maxOutput").equals(8) ? 7 : 19);
        });
        for (var lane : List.of(qwen,glm)) {
            assertThat(wallets.get(lane.user()).getReserved()).isEqualByComparingTo("0.16");
            assertThat(wallets.get(lane.user()).getBalance()).isEqualByComparingTo("1");
        }
        // Prove the minute import did not authorize a debit before fallback expiry.
        assertThat(Races.run(N,i->stops.resolve(orders.get(2*i+1).attempt().getRequestId()))).isZero();
        assertThat(db.update("""
            update requests set settle_by=now(3)-interval 1 second
            where user_id=? and state_reason='AWAITING_USAGE'
            """,glm.user())).isEqualTo(N);
        assertThat(Races.run(64,i->stops.resolve(orders.get(i/2).attempt().getRequestId()))).isEqualTo(32);
        for (int i=0;i<orders.size();i++) {
            boolean audited=i%2==0;
            var row=db.queryForMap("""
                select r.state,r.estimate_rule,r.billed_output_tokens,-l.amount paid
                  from requests r join wallet_ledger l on l.idem_key=concat('charge:',r.request_id)
                  and l.user_id=r.user_id and l.entry_type='CHARGE' where r.request_id=?
                """,orders.get(i).attempt().getRequestId());
            assertThat(row.get("state")).isEqualTo("SUCCEEDED");
            assertThat(row.get("estimate_rule")).isEqualTo(audited?"STOP_STATEMENT":"STOP_BPE");
            assertThat(row.get("billed_output_tokens")).isEqualTo(audited?8+i/2:1);
            // Qwen uses 27 + 4 * 0.25 input credits. GLM never bills the pooled 208-token difference.
            assertThat((BigDecimal)row.get("paid")).isEqualByComparingTo(BigDecimal.valueOf(audited?44+i:23,6));
        }
        assertThat(wallets.get(qwen.user()).getBalance()).isEqualByComparingTo("0.999056");
        assertThat(wallets.get(glm.user()).getBalance()).isEqualByComparingTo("0.999632");
        for (var lane : List.of(qwen,glm)) {
            assertThat(wallets.get(lane.user()).getReserved()).isEqualByComparingTo("0");
            assertThat(db.queryForObject("select count(*) from wallet_ledger where user_id=? and entry_type='CHARGE'",
                    Integer.class,lane.user())).isEqualTo(N);
            assertThat(reconciliation.run(lane.user()).ok()).isTrue();
            models.changeModelStatus(lane.model(),"DISABLED");
        }
    }
}
