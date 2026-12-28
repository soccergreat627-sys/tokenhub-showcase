package com.tokenhub.billing;

import com.tokenhub.common.BizException;
import com.tokenhub.common.Ulid;
import com.tokenhub.service.*;
import com.tokenhub.upstream.AttemptRecorder;
import com.tokenhub.upstream.RouteSelector;
import com.tokenhub.upstream.UpstreamResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class GlmMinuteTest {
    private static final String MODEL="glm-4-flashx-250414";
    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;
    @Autowired ModelCatalogService models;
    @Autowired UserService users;
    @Autowired ApiKeyService keys;
    @Autowired WalletService wallets;
    @Autowired ReservationService reservations;
    @Autowired StopSettlements stops;
    @Autowired SettlementService settlement;
    @Autowired AttemptRecorder recorder;
    @Autowired ReconciliationService reconciliation;
    @Autowired GlmMinute disabled;
    @Autowired ConsoleSessions sessions;
    private GlmMinute minutes;
    private RouteSelector.Selected selected;
    private long user, key, provider, model, pricing, minute;

    @BeforeEach void setup() {
        long tag=System.nanoTime();
        user=users.create("gm_"+tag,null).getId();
        key=keys.create(user,"gm").entity().getId();
        wallets.grant(user,BigDecimal.ONE,"gm-"+tag,null);
        model=models.createModel("gm-"+tag,1024).getId();
        pricing=models.addPricing(model,BigDecimal.ONE,BigDecimal.TWO).getId();
        var channel=models.createProvider("gm-"+tag,"http://localhost",null);
        provider=channel.getId();
        var price=new BigDecimal("0.1");
        selected=new RouteSelector.Selected(models.addRoute(model,provider,MODEL,10,price,price),channel);
        minutes=new GlmMinute(db,String.valueOf(provider));
        minute=db.queryForObject("select floor(unix_timestamp()/60)*60-180",Long.class);
    }

    private String order(boolean stopped,int max,int in,int out) {
        String rid=reservations.reserve(new ReserveCommand(user,key,null,new BigDecimal("0.01"),
                model,pricing,128,max,stopped)).getRequestId();
        var call=recorder.prepare(rid,1,selected);
        call.setProviderResponseId(Ulid.next());
        if (stopped) {
            recorder.stopped(call,"CLIENT_STOP");
            db.update("""
                update requests set state_reason='AWAITING_USAGE',delivered_tokens=1,
                  first_content_at=from_unixtime(?+1),stop_at=from_unixtime(?+2),
                  settle_by=now(3)+interval 120 second where request_id=?
                """,minute,minute,rid);
            db.update("""
                insert into stop_settlements(request_id,attempt_id,fallback_input,fallback_output,glm_bpe)
                values (?,?,?,?,1)
                """,rid,call.getAttemptId(),in,out);
        } else {
            recorder.completed(call,selected.route(),new UpstreamResult(null,in,out,call.getProviderResponseId()));
            settlement.settle(rid,BigDecimal.valueOf(in+2L*out,6));
        }
        db.update("update upstream_attempts set started_at=from_unixtime(?),ended_at=from_unixtime(?) where request_id=?",
                minute,minute+3,rid);
        return rid;
    }

    private GlmMinute.Bill bill(int n,int tokens) {
        return new GlmMinute.Bill(provider,MODEL,minute,n,tokens,BigDecimal.valueOf(tokens,7).toPlainString(),true,true);
    }

    private void expire(String rid) {
        db.update("update requests set settle_by=now(3)-interval 1 second where request_id=?",rid);
        assertThat(stops.resolve(rid)).isTrue();
        assertThat(stops.resolve(rid)).isFalse();
    }

    @Test void knownRequestsLeaveExactlyOneTotalAndNoInventedSplit() {
        order(false,100,21,24);
        order(false,100,20,25);
        String rid=order(true,128,21,1);
        var b=bill(3,239);
        var report=minutes.submit(b,user);
        assertThat(report.mode()).isEqualTo("EXACT_TOTAL");
        assertThat(report.knownTokens()).isEqualTo(90);
        assertThat(report.unknownTokens()).isEqualTo(149);
        assertThat(report.allocations()).isEmpty();
        assertThat(minutes.submit(b,user).replayed()).isTrue();
        assertThat(stops.resolve(rid)).isTrue();
        assertThat(stops.resolve(rid)).isFalse();
        assertThat(minutes.submit(b,user).replayed()).isTrue();
        var row=db.queryForMap("select * from requests where request_id=?",rid);
        assertThat(row.get("estimate_rule")).isEqualTo("STOP_TOTAL");
        assertThat(row.get("billed_output_tokens")).isNull();
        assertThat(row.get("billed_input_tokens")).isNull();
        assertThat(db.queryForObject("select total_paid from stop_settlements where request_id=?",BigDecimal.class,rid))
                .isEqualByComparingTo("0.0000149");
        assertThat(db.queryForObject("select -amount from wallet_ledger where idem_key=?",BigDecimal.class,"charge:"+rid))
                .isEqualByComparingTo("0.000149");
        assertThat(reconciliation.run(user).ok()).isTrue();
        assertThatThrownBy(()->minutes.submit(bill(3,240),user)).isInstanceOf(BizException.class);
    }

    @Test void twoStopsShareTheWindowButNeverShareADebit() {
        order(false,32,21,24);
        String first=order(true,24,15,1);
        String second=order(true,24,15,1);
        var b=bill(3,135);
        var report=minutes.submit(b,user);
        assertThat(report.mode()).isEqualTo("SIMULATION");
        assertThat(report.residual()).isEqualTo(58);
        assertThat(report.unallocated()).isEqualTo(12);
        assertThat(report.allocations()).hasSize(2).allSatisfy(row->{
            assertThat(row.get("walletCharge")).isNull();
            assertThat(row.get("equalExtra")).isEqualTo(29);
            assertThat(row.get("cappedExtra")).isEqualTo(23);
            assertThat(row.get("weightedExtra")).isEqualTo(23);
            assertThat((BigDecimal)row.get("simulatedCost")).isEqualByComparingTo("0.0000039");
            assertThat((BigDecimal)row.get("simulatedCharge")).isEqualByComparingTo("0.000063");
        });
        assertThat(stops.resolve(first)).isFalse();
        assertThat(stops.resolve(second)).isFalse();
        expire(first);
        expire(second);
        assertThat(minutes.submit(b,user).replayed()).isTrue();
        assertThat(minutes.report(provider,minute).allocations()).hasSize(2)
                .allSatisfy(row->assertThat(new BigDecimal((String)row.get("walletCharge"))).isEqualByComparingTo("0.000017"));
        assertThat(wallets.get(user).getReserved()).isEqualByComparingTo("0");
        assertThat(reconciliation.run(user).ok()).isTrue();
    }

    @Test void signedResidualStaysVisibleAndDoesNotAssignNegativeTokens() {
        order(true,24,21,10);
        order(true,24,21,10);
        var report=minutes.submit(bill(2,60),user);
        assertThat(report.unallocated()).isEqualTo(-2);
        assertThat(report.allocations()).allSatisfy(row->assertThat(row.get("cappedExtra")).isEqualTo(0));
    }

    @Test void rejectWrongTariffCountsOrCrossMinuteAndNeverTouchHold() {
        String rid=order(true,24,21,1);
        assertThatThrownBy(()->minutes.submit(bill(2,45),user)).isInstanceOf(BizException.class);
        assertThatThrownBy(()->minutes.submit(bill(1,153),user)).isInstanceOf(BizException.class);
        assertThatThrownBy(()->minutes.submit(new GlmMinute.Bill(provider,MODEL,minute,1,45,"0.00004",true,true),
                user)).isInstanceOf(BizException.class);
        db.update("update upstream_attempts set ended_at=from_unixtime(?) where request_id=?",minute+60,rid);
        assertThatThrownBy(()->minutes.submit(bill(1,45),user)).isInstanceOf(BizException.class);
        assertThat(stops.resolve(rid)).isFalse();
        assertThat(wallets.get(user).getReserved()).isEqualByComparingTo("0.01");
    }

    @Test void aLateBillCannotReopenOrTopUpADebit() {
        String rid=order(true,24,21,1);
        expire(rid);
        assertThat(minutes.submit(bill(1,45),user).mode()).isEqualTo("LATE_TOTAL");
        assertThat(stops.resolve(rid)).isFalse();
        assertThat(wallets.get(user).getBalance()).isEqualByComparingTo("0.999977");
    }

    @Test void dedicatedChannelAndAdminAreRequired() throws Exception {
        var member=users.create("gm_login_"+System.nanoTime(),null);
        String password=Ulid.next();
        sessions.setPassword(member.getId(),password);
        var auth="Bearer "+sessions.login(member.getUsername(),password).token();
        mvc.perform(post("/api/admin/reconciliation/glm-minute").header("Authorization",auth)
           .contentType("application/json").content("{}")).andExpect(status().isForbidden());
        assertThatThrownBy(()->disabled.submit(bill(1,45),user)).isInstanceOf(BizException.class);
        assertThatThrownBy(()->minutes.submit(new GlmMinute.Bill(provider,MODEL,minute,1,45,"0.0000045",true,false),
                user)).isInstanceOf(BizException.class);
    }
}
