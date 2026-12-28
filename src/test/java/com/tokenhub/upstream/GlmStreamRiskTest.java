package com.tokenhub.upstream;

import com.tokenhub.billing.ReservationService;
import com.tokenhub.billing.ReserveCommand;
import com.tokenhub.billing.SettlementService;
import com.tokenhub.entity.RequestTicket;
import com.tokenhub.entity.UpstreamAttempt;
import com.tokenhub.service.*;
import com.tokenhub.stream.StreamStops;
import com.tokenhub.support.Races;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.*;

/** Calls only the transactional preparation and settlement methods. No supplier client or HTTP. */
@SpringBootTest(properties = {"tokenhub.procurement.per-attempt=0.000064",
        "tokenhub.procurement.daily-per-provider=0.000512",
        "tokenhub.procurement.glm-risk-provider=0.000192", "tokenhub.procurement.glm-risk-user=0.000128"})
class GlmStreamRiskTest {
    @Autowired JdbcTemplate db;
    @Autowired AttemptRecorder recorder;
    @Autowired ReservationService reservations;
    @Autowired SettlementService settlements;
    @Autowired ModelCatalogService catalog;
    @Autowired UserService users;
    @Autowired ApiKeyService keys;
    @Autowired WalletService wallets;
    @Autowired SupplierAccounting supplier;
    @Autowired StreamStops stops;
    private RouteSelector.Selected selected;
    private long model, price, provider;
    private Member a, b;
    private record Member(long id, long first, long second) {}
    private record Call(RequestTicket ticket, UpstreamAttempt attempt) {}
    private final ConcurrentHashMap<String, Call> open = new ConcurrentHashMap<>();

    private Member member() {
        long id = users.create("risk_" + System.nanoTime(), null).getId();
        wallets.grant(id, BigDecimal.ONE, "risk-" + id, "seed");
        return new Member(id, keys.create(id,"first").entity().getId(), keys.create(id,"second").entity().getId());
    }

    @BeforeEach void setup() {
        String tag = "risk-" + System.nanoTime();
        var p = catalog.createProvider(tag, "https://open.bigmodel.cn/api/paas/v4", null);
        provider = p.getId();
        model = catalog.createModel(tag, 128).getId();
        price = catalog.addPricing(model, BigDecimal.ONE, BigDecimal.ONE).getId();
        selected = new RouteSelector.Selected(catalog.addRoute(model, provider, "glm", 1,
                BigDecimal.ONE, BigDecimal.ONE), catalog.setStreamPolicy(provider, "DISCONNECT", "CONSERVATIVE"));
        a = member();
        b = member();
    }

    private Call prepare(Member member, boolean secondKey, int output) {
        var ticket = reservations.reserve(new ReserveCommand(member.id, secondKey ? member.second : member.first,
                null, BigDecimal.valueOf(16 + output, 6), model, price, 16, output, true));
        String rid = ticket.getRequestId();
        try {
            // Mirror UpstreamCaller. A randomly selected daily-budget lane can be full
            // even when the provider still has capacity. No upstream call has happened.
            UpstreamAttempt prepared;
            try {
                prepared = recorder.prepare(rid, 1, selected);
            } catch (ProcurementLimits.NeedsPooledBudget emptyLane) {
                prepared = recorder.prepareAcrossLanes(rid, 1, selected);
            }
            var call = new Call(ticket, prepared);
            open.put(rid, call);
            return call;
        } catch (RuntimeException e) {
            settlements.release(rid, "DECLINED");
            throw e;
        }
    }

    @AfterEach void cleanup() {
        open.forEach((rid,call) -> {
            recorder.stopped(call.attempt, "TEST_END");
            settlements.release(rid, "TEST_END");
        });
    }

    private boolean tryPrepare(Member member, int index) {
        try {
            prepare(member, index % 2 == 0, 48);
            return true;
        } catch (ProcurementLimits.Denied refused) {
            return false;
        }
    }

    @Test void bothKeysShareOneLimitAndMembersShareTheProviderLimit() throws Exception {
        assertThat(Races.run(12, i -> tryPrepare(a, i))).isEqualTo(2);
        assertThat(Races.run(10, i -> tryPrepare(b, i))).isOne();
        assertThat(db.queryForObject("select sum(exposure) from procurement_commitments where provider_id=?",
                BigDecimal.class, provider)).isEqualByComparingTo("0.000192");
        assertThat(db.queryForObject("select count(*) from upstream_attempts where provider_id=?",
                Integer.class, provider)).isEqualTo(3);
    }

    @Test void onlyCompletedReportedStreamsReturnTheirRiskCapacity() throws Exception {
        var call = prepare(a, false, 48);
        prepare(a, true, 48);
        assertThat(recorder.completeStream(call.attempt, selected.route(),
                new UpstreamResult(null, 4, 8, "receipt"), 8)).isTrue();
        assertThat(tryPrepare(a, 1)).isFalse(); // wallet transaction still pending
        assertThat(settlements.settleReportedStream(call.ticket, BigDecimal.valueOf(12, 6), false)).isTrue();
        open.remove(call.ticket.getRequestId());
        assertThat(Races.run(8, i -> tryPrepare(a, i))).isOne();
        assertThat(db.queryForObject("select sum(exposure) from procurement_commitments where provider_id=?",
                BigDecimal.class, provider)).isEqualByComparingTo("0.000192");
    }

    @Test void pendingStopRejectsLongRequestsAcrossKeysButAllowsExplicitShortRequests() {
        var first = prepare(a, false, 48);
        String rid = first.ticket.getRequestId();
        assertThat(stops.request(rid, a.id)).isTrue();
        recorder.stopped(first.attempt, "CLIENT_STOP");
        assertThat(settlements.release(rid, "CLIENT_STOP")).isTrue();
        open.remove(rid);
        assertThatThrownBy(() -> prepare(a, true, 33)).isInstanceOfSatisfying(ProcurementLimits.Denied.class,
                e -> assertThat(e.getCode()).isEqualTo("GLM_STREAM_STOP_LIMIT"));
        prepare(a, true, 32);
        prepare(b, false, 48);
        assertThat(db.queryForObject("select occupied from glm_stream_risk_days where provider_id=? and scope_id=?",
                BigDecimal.class, provider, a.id)).isEqualByComparingTo("0.000112");
    }

    @Test void failureAndEstimatedUsageNeverReturnRiskCapacity() {
        var missing = prepare(a, false, 48);
        var failed = prepare(a, true, 48);
        recorder.stopped(missing.attempt, "NO_USAGE");
        recorder.stopped(failed.attempt, "BROKEN");
        assertThat(settlements.settleEstimate(missing.ticket.getRequestId(),
                catalog.currentPricing(model), 1, 1, "NO_USAGE", 0, false)).isTrue();
        assertThat(settlements.release(failed.ticket.getRequestId(), "BROKEN")).isTrue();
        open.clear();
        assertThatThrownBy(() -> prepare(a, false, 1)).isInstanceOfSatisfying(ProcurementLimits.Denied.class,
                e -> assertThat(e.getCode()).isEqualTo("GLM_STREAM_USER_RISK"));
    }

    @Test void verifiedTotalClearsTheRestrictionWhileAnEstimateDoesNot() {
        var first=prepare(a,false,48);
        String rid=first.ticket.getRequestId();
        assertThat(stops.request(rid,a.id)).isTrue();
        recorder.stopped(first.attempt,"CLIENT_STOP");
        db.update("update requests set state_reason='AWAITING_USAGE',settle_by=now(3)+interval 120 second where request_id=?",rid);
        db.update("insert into stop_settlements(request_id,attempt_id,fallback_input,fallback_output) values (?,?,4,1)",
                rid,first.attempt.getAttemptId());
        assertThatThrownBy(()->prepare(a,true,48)).isInstanceOfSatisfying(ProcurementLimits.Denied.class,
                e->assertThat(e.getCode()).isEqualTo("GLM_STREAM_STOP_LIMIT"));
        db.update("update stop_settlements set evidence='TOTAL',total_tokens=12,total_paid=0.000012 where request_id=?",rid);
        assertThat(deferred.resolve(rid)).isTrue();
        open.remove(rid);
        prepare(a,true,48);
    }

    @Autowired com.tokenhub.billing.StopSettlements deferred;

    @Test void anInvoiceClearsOnlyTheStopRestriction() {
        var first = prepare(a, false, 48);
        String rid = first.ticket.getRequestId();
        assertThat(stops.request(rid, a.id)).isTrue();
        recorder.stopped(first.attempt, "CLIENT_STOP");
        assertThat(settlements.release(rid, "CLIENT_STOP")).isTrue();
        open.remove(rid);
        supplier.record(new SupplierAccounting.Batch(java.util.List.of(
                new SupplierAccounting.Item(first.attempt.getAttemptId(), 4, 8, "0.000012"))), a.id);
        prepare(a, true, 48);
        assertThatThrownBy(() -> prepare(a, true, 1)).isInstanceOfSatisfying(ProcurementLimits.Denied.class,
                e -> assertThat(e.getCode()).isEqualTo("GLM_STREAM_USER_RISK"));
    }

    @Test void endpointScopeIsExact() {
        assertThat(GlmStreamRisk.applies("https://OPEN.BIGMODEL.CN:443/api/paas/v4/")).isTrue();
        assertThat(GlmStreamRisk.applies("http://127.0.0.1:9001/v1")).isFalse();
        assertThat(GlmStreamRisk.applies("https://open.bigmodel.cn.example/api/paas/v4")).isFalse();
    }
}
