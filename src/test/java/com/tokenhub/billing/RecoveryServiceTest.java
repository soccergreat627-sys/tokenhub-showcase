package com.tokenhub.billing;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tokenhub.billing.RecoveryService.Outcome;
import com.tokenhub.entity.LedgerEntry;
import com.tokenhub.entity.LlmModel;
import com.tokenhub.entity.ModelRoute;
import com.tokenhub.entity.RequestTicket;
import com.tokenhub.entity.UpstreamAttempt;
import com.tokenhub.entity.UpstreamProvider;
import com.tokenhub.entity.Wallet;
import com.tokenhub.mapper.LedgerMapper;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.mapper.UpstreamAttemptMapper;
import com.tokenhub.mapper.WalletMapper;
import com.tokenhub.service.ApiKeyService;
import com.tokenhub.service.ModelCatalogService;
import com.tokenhub.service.ReconciliationService;
import com.tokenhub.service.ReconciliationService.Check;
import com.tokenhub.service.UserService;
import com.tokenhub.service.WalletService;
import com.tokenhub.stream.StreamStops;
import com.tokenhub.stream.ReplayStore;
import com.tokenhub.stream.SealedReplyFixture;
import com.tokenhub.support.Races;
import com.tokenhub.upstream.AttemptRecorder;
import com.tokenhub.upstream.RouteSelector;
import com.tokenhub.upstream.UpstreamException;
import com.tokenhub.upstream.UpstreamResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/** 网关死在半路，单子停在那儿。一种停法一个测试：恢复任务该不该收钱、收多少。收完，十条对账都得过。 */
@SpringBootTest
@Timeout(60)
class RecoveryServiceTest {

    private static final BigDecimal SEED = BigDecimal.ONE;
    private static final BigDecimal HOLD = new BigDecimal("0.01");

    @Autowired RecoveryService recovery;
    @Autowired ReplayStore store;
    @Autowired ReservationService reservationService;
    @Autowired SettlementService settlementService;
    @Autowired AttemptRecorder recorder;
    @Autowired StreamStops stops;
    @Autowired CostCalculator costCalculator;
    @Autowired ReconciliationService reconciliation;
    @Autowired ModelCatalogService catalog;
    @Autowired UserService userService;
    @Autowired ApiKeyService apiKeyService;
    @Autowired WalletService walletService;
    @Autowired RequestTicketMapper ticketMapper;
    @Autowired UpstreamAttemptMapper attemptMapper;
    @Autowired WalletMapper walletMapper;
    @Autowired LedgerMapper ledgerMapper;
    @Autowired JdbcTemplate jdbc;

    private Long userId;
    private Long keyId;
    private Long modelId;
    private Long pricingId;
    private RouteSelector.Selected provider;

    @BeforeEach
    void oneMemberAndOneProvider() {
        long tag = System.nanoTime();
        userId = userService.create("rec_" + tag, null).getId();
        walletService.grant(userId, SEED, "rec-" + tag, null);
        keyId = apiKeyService.create(userId, "t").entity().getId();
        LlmModel model = catalog.createModel("rec-" + tag, 1024);
        modelId = model.getId();
        pricingId = catalog.addPricing(modelId, BigDecimal.ONE, BigDecimal.TWO).getId();   // 每百万：输入 1，输出 2
        UpstreamProvider up = catalog.createProvider("rec-" + tag, "http://localhost", null);
        ModelRoute route = catalog.addRoute(modelId, up.getId(), "m", 10, new BigDecimal("0.5"), BigDecimal.ONE);
        provider = new RouteSelector.Selected(route, up);
    }

    // ---------- 把单子摆成"停在半路"的样子，用的都是网关自己的代码 ----------

    private String reserved(boolean stream) {
        return reservationService.reserve(new ReserveCommand(userId, keyId, null, HOLD, modelId, pricingId, 100, 64, stream)).getRequestId();
    }

    /** 流式：开口了，估的输入是 14 个，记过一次进度，发出去 delivered 个。 */
    private void spoke(String rid, int delivered) {
        assertThat(ticketMapper.markFirstContent(rid, 14)).isEqualTo(1);
        if (delivered > 0) {
            assertThat(ticketMapper.checkpoint(rid, delivered)).isEqualTo(1);
        }
    }

    private void answered(UpstreamAttempt call) {
        recorder.completed(call, provider.route(), new UpstreamResult(null, 9, 40, "r"));      // 9 + 40 × 2 = 89
    }

    // ---------- 收完以后该是什么样 ----------

    private RequestTicket ticket(String rid) {
        return ticketMapper.selectOne(new LambdaQueryWrapper<RequestTicket>().eq(RequestTicket::getRequestId, rid));
    }

    private List<String> callStates(String rid) {
        return attemptMapper.selectList(new LambdaQueryWrapper<UpstreamAttempt>().eq(UpstreamAttempt::getRequestId, rid)
                .orderByAsc(UpstreamAttempt::getAttemptNo)).stream().map(UpstreamAttempt::getState).toList();
    }

    private void assertFree(String rid) {
        RequestTicket t = ticket(rid);
        assertThat(t.getState()).isEqualTo("FAILED");
        assertThat(t.getStateReason()).isEqualTo("RECOVERED");
        assertThat(t.getUsageSource()).isNull();
        assertThat(t.getFinishedAt()).isNotNull();
        assertMoney(BigDecimal.ZERO);
    }

    private void assertCharged(String rid, String usageSource, int delivered, String charge) {
        RequestTicket t = ticket(rid);
        assertThat(t.getState()).isEqualTo("SUCCEEDED");
        assertThat(t.getStateReason()).isEqualTo("RECOVERED");
        assertThat(t.getUsageSource()).isEqualTo(usageSource);
        assertThat(t.getDeliveredTokens()).isEqualTo(delivered);
        assertThat(t.getFinishedAt()).isNotNull();
        assertMoney(new BigDecimal(charge));
    }

    /** 余额少了这么多，什么都不占着，流水里正好有这一笔，十条对账都过（只允许"平台可能要垫钱"这条提醒）。 */
    private void assertMoney(BigDecimal charge) {
        Wallet w = walletMapper.selectById(userId);
        assertThat(w.getBalance()).isEqualByComparingTo(SEED.subtract(charge));
        assertThat(w.getReserved()).isEqualByComparingTo("0");
        List<LedgerEntry> charges = ledgerMapper.selectList(new LambdaQueryWrapper<LedgerEntry>()
                .eq(LedgerEntry::getUserId, userId).eq(LedgerEntry::getEntryType, "CHARGE"));
        assertThat(charges).hasSize(charge.signum() == 0 ? 0 : 1);
        assertThat(reconciliation.run(userId).checks()).filteredOn(c -> !c.ok()).extracting(Check::code).isSubsetOf("PLATFORM_PAID");
    }

    // ---------- 一种停法一个测试 ----------

    @Test
    void neverCalledAnybody() {
        String rid = reserved(false);
        assertThat(recovery.finish(rid)).isEqualTo(Outcome.RELEASED);
        assertFree(rid);
        assertThat(callStates(rid)).isEmpty();
    }

    @Test
    void calledButNoAnswerYet() {
        String rid = reserved(false);
        recorder.prepare(rid, 1, provider);
        assertThat(recovery.finish(rid)).isEqualTo(Outcome.RELEASED);
        assertFree(rid);
        assertThat(callStates(rid)).as("上游可能收了我们的钱，说不清").containsExactly("UNKNOWN");
    }

    /** 非流式：回答拿到了，还没结账就死了。成员什么都没收到，不收他的钱，平台垫。 */
    @Test
    void answeredButNeverHandedOver() {
        String rid = reserved(false);
        answered(recorder.prepare(rid, 1, provider));
        assertThat(recovery.finish(rid)).isEqualTo(Outcome.RELEASED);
        assertFree(rid);
        assertThat(callStates(rid)).as("上游报的用量还留着").containsExactly("COMPLETED");
    }

    /** 流式：单子上记了"要开口了"，第一次进度还没记上。 */
    @Test
    void aboutToSayTheFirstWord() {
        String rid = reserved(true);
        recorder.prepare(rid, 1, provider);
        spoke(rid, 0);
        assertThat(recovery.finish(rid)).isEqualTo(Outcome.RELEASED);
        assertFree(rid);
        assertThat(callStates(rid)).containsExactly("UNKNOWN");
    }

    @Test
    void cutOffInTheMiddle() {
        String rid = reserved(true);
        recorder.prepare(rid, 1, provider);
        spoke(rid, 37);
        assertThat(recovery.finish(rid)).isEqualTo(Outcome.RELEASED);
        assertFree(rid);
        assertThat(callStates(rid)).containsExactly("UNKNOWN");
    }

    /** 流式：说完了，上游的用量也记下了，还没结账就死了。有准数，就不用估的。 */
    @Test
    void legacyStreamFinishedTalkingButNotSettled() {
        String rid = reserved(true);
        jdbc.update("update requests set replay_enabled=0 where request_id=?", rid);
        UpstreamAttempt call = recorder.prepare(rid, 1, provider);
        spoke(rid, 37);
        answered(call);
        assertThat(recovery.finish(rid)).isEqualTo(Outcome.CHARGED);
        assertCharged(rid, "REPORTED", 37, "0.000089");
        assertThat(callStates(rid)).containsExactly("COMPLETED");
    }

    @Test
    void completedStreamSurvivesCrashBeforeBillingAndRejectsAStaleReplay() {
        String rid = reserved(true);
        UpstreamAttempt call = recorder.prepare(rid, 1, provider);
        UpstreamAttempt stale = attemptMapper.selectById(call.getId());
        spoke(rid, 3);
        SealedReplyFixture.save(store, rid, false);
        assertThat(recorder.completeStream(call, provider.route(), new UpstreamResult(null, 9, 40, "original"), 37))
                .isTrue();

        RequestTicket pending = ticket(rid);
        assertThat(pending.getState()).isEqualTo("IN_FLIGHT");
        assertThat(pending.getStateReason()).isEqualTo("FINALIZING");
        assertThat(pending.getDeliveredTokens()).isEqualTo(37);
        UpstreamAttempt saved = attemptMapper.selectById(call.getId());
        assertThat(saved.getState()).isEqualTo("COMPLETED");
        assertThat(saved.getProviderResponseId()).isEqualTo("original");
        assertThat(saved.getPromptTokens()).isEqualTo(9);
        assertThat(saved.getCompletionTokens()).isEqualTo(40);
        assertThat(saved.getCost()).isEqualByComparingTo("0.0000445");
        assertThat(recorder.completeStream(stale, provider.route(), new UpstreamResult(null, 1, 2, "replay"), 2))
                .isFalse();
        assertThat(ticket(rid)).isEqualTo(pending);
        assertThat(attemptMapper.selectById(call.getId())).isEqualTo(saved);

        assertThat(recovery.finish(rid)).isEqualTo(Outcome.CHARGED);
        assertThat(recovery.finish(rid)).isEqualTo(Outcome.ALREADY_FINISHED);
        assertCharged(rid, "REPORTED", 37, "0.000089");
    }

    @Test
    void exactlyOneChargeWhenOnlineFinalizersAndRecoveryCompeteForAReportedStream() throws Exception {
        String rid = reserved(true);
        RequestTicket held = ticket(rid);
        UpstreamAttempt call = recorder.prepare(rid, 1, provider);
        spoke(rid, 3);
        SealedReplyFixture.save(store, rid, false);
        assertThat(recorder.completeStream(call, provider.route(), new UpstreamResult(null, 9, 40, "race"), 37))
                .isTrue();

        BigDecimal cost = new BigDecimal("0.000089");
        int winners = Races.run(32, i -> i % 2 == 0
                ? settlementService.settleReportedStream(held, cost, false)
                : recovery.finish(rid) == Outcome.CHARGED);

        assertThat(winners).isOne();
        assertThat(recovery.finish(rid)).isEqualTo(Outcome.ALREADY_FINISHED);
        assertThat(settlementService.settleReportedStream(held, cost, false)).isFalse();
        RequestTicket finished = ticket(rid);
        assertThat(finished.getState()).isEqualTo("SUCCEEDED");
        assertThat(finished.getUsageSource()).isEqualTo("REPORTED");
        assertThat(finished.getDeliveredTokens()).isEqualTo(37);
        assertMoney(cost);
    }

    @Test
    void recoverableZeroOutputReplyStillHasAValidPromptCharge() {
        String rid = reserved(true);
        UpstreamAttempt call = recorder.prepare(rid, 1, provider);
        spoke(rid, 0);
        SealedReplyFixture.save(store, rid, true);
        assertThat(recorder.completeStream(call, provider.route(), new UpstreamResult(null, 9, 0, "empty"), 0))
                .isTrue();
        assertThat(recovery.finish(rid)).isEqualTo(Outcome.CHARGED);
        assertThat(recovery.finish(rid)).isEqualTo(Outcome.ALREADY_FINISHED);
        assertCharged(rid, "REPORTED", 0, "0.000009");
    }

    @Test
    void sealedTailWithoutFirstPageDoesNotQualifyForBilling() {
        String rid = reserved(true);
        UpstreamAttempt call = recorder.prepare(rid, 1, provider);
        spoke(rid, 3);
        SealedReplyFixture.save(store, rid, false);
        assertThat(recorder.completeStream(call, provider.route(), new UpstreamResult(null, 9, 40, "gap"), 37))
                .isTrue();
        jdbc.update("delete from stream_pages where request_id=? and first_seq=1", rid);
        assertThat(recovery.finish(rid)).isEqualTo(Outcome.RELEASED);
        assertFree(rid);
    }

    @Test
    void crashBeforeEmptyReplyIsAcknowledgedReleasesCustomerFundsButPreservesProviderCost() {
        String rid = reserved(true);
        RequestTicket held = ticket(rid);
        UpstreamAttempt call = recorder.prepare(rid, 1, provider);
        assertThat(recorder.completeStream(call, provider.route(), new UpstreamResult(null, 9, 0, "empty"), 0))
                .isTrue();

        // 没有交付内容，结束帧也无法确认。恢复任务选择免单，保留平台承担的输入成本。
        assertThat(recovery.finish(rid)).isEqualTo(Outcome.RELEASED);
        assertThat(settlementService.settleReportedStream(held, new BigDecimal("0.000009"), false)).isFalse();
        assertThat(attemptMapper.selectById(call.getId()).getCost()).isEqualByComparingTo("0.0000045");
        assertFree(rid);
    }

    @Test
    void acceptedStopPreventsStreamCompletionFromWritingEitherRow() {
        String rid = reserved(true);
        UpstreamAttempt call = recorder.prepare(rid, 1, provider);
        spoke(rid, 3);
        assertThat(stops.request(rid, userId)).isTrue();
        RequestTicket stopped = ticket(rid);
        assertThat(stopped.getStateReason()).isEqualTo("STOPPING");
        UpstreamAttempt prepared = attemptMapper.selectById(call.getId());
        assertThat(prepared.getState()).isEqualTo("PREPARED");

        assertThat(recorder.completeStream(call, provider.route(), new UpstreamResult(null, 9, 40, "late"), 37))
                .isFalse();
        assertThat(ticket(rid)).isEqualTo(stopped);
        assertThat(attemptMapper.selectById(call.getId())).isEqualTo(prepared);
        assertThat(recovery.finish(rid)).isEqualTo(Outcome.RELEASED);
        assertFree(rid);
    }

    @Test
    void closedAttemptCannotMoveAnOpenStreamIntoFinalization() {
        String rid = reserved(true);
        UpstreamAttempt call = recorder.prepare(rid, 1, provider);
        UpstreamAttempt stale = attemptMapper.selectById(call.getId());
        spoke(rid, 3);
        recorder.stopped(call, "UPSTREAM_BROKEN");
        UpstreamAttempt closed = attemptMapper.selectById(call.getId());
        assertThat(closed.getState()).isEqualTo("UNKNOWN");
        RequestTicket pending = ticket(rid);
        assertThat(pending.getState()).isEqualTo("IN_FLIGHT");
        assertThat(pending.getStateReason()).isNull();

        assertThat(recorder.completeStream(stale, provider.route(), new UpstreamResult(null, 9, 40, "late"), 37))
                .isFalse();
        assertThat(ticket(rid)).isEqualTo(pending);
        assertThat(attemptMapper.selectById(call.getId())).isEqualTo(closed);
        assertThat(recovery.finish(rid)).isEqualTo(Outcome.RELEASED);
        assertFree(rid);
    }

    /** 流式：整篇回答都在扣着的那一段里，一个字都没发出去。上游报了用量也不收。 */
    @Test
    void everythingWasStillHeldBack() {
        String rid = reserved(true);
        UpstreamAttempt call = recorder.prepare(rid, 1, provider);
        spoke(rid, 0);
        answered(call);
        assertThat(recovery.finish(rid)).isEqualTo(Outcome.RELEASED);
        assertFree(rid);
        assertThat(callStates(rid)).containsExactly("COMPLETED");
    }

    @Test
    void theFirstProviderHadFailedAndTheSecondWasTalking() {
        String rid = reserved(true);
        recorder.failed(recorder.prepare(rid, 1, provider), UpstreamException.badStatus("a", 500, null, null));
        recorder.prepare(rid, 2, provider);
        spoke(rid, 5);
        assertThat(recovery.finish(rid)).isEqualTo(Outcome.RELEASED);
        assertFree(rid);
        assertThat(callStates(rid)).as("已经有结果的不动它").containsExactly("FAILED", "UNKNOWN");
    }

    @Test
    void evenLargeIncompleteCheckpointsAreFree() {
        String rid = reserved(true);
        recorder.prepare(rid, 1, provider);
        spoke(rid, 9000);                                                     // 14 + 18000 = 0.018014，占着的只有 0.01
        assertThat(recovery.finish(rid)).isEqualTo(Outcome.RELEASED);
        assertFree(rid);
    }

    @Test
    void whatIsFinishedStaysAsItIs() {
        String paid = reserved(false);
        answered(recorder.prepare(paid, 1, provider));
        settlementService.settle(paid, new BigDecimal("0.000089"));
        String failed = reserved(false);
        settlementService.release(failed, "NO_ROUTE");
        RequestTicket paidBefore = ticket(paid);
        RequestTicket failedBefore = ticket(failed);

        assertThat(recovery.finish(paid)).isEqualTo(Outcome.ALREADY_FINISHED);
        assertThat(recovery.finish(failed)).isEqualTo(Outcome.ALREADY_FINISHED);
        assertThat(ticket(paid)).isEqualTo(paidBefore);
        assertThat(ticket(failed)).isEqualTo(failedBefore);
        assertMoney(new BigDecimal("0.000089"));
    }

    // ---------- 抢 ----------

    /** 启动那一次和每分钟那一次撞上了，或者开了两台网关：只有一个能收。 */
    @Test
    void onlyOneRecoveryWins() throws Exception {
        String rid = reserved(true);
        recorder.prepare(rid, 1, provider);
        spoke(rid, 37);
        assertThat(Races.run(10, i -> recovery.finish(rid) == Outcome.RELEASED)).isEqualTo(1);
        assertFree(rid);
    }

    /**
     * 看错了，那边其实还活着，正好也在收尾：先写"上游报了用量"，再结账。恢复任务可能插在它前面、中间、后面，前两种都得碰上过才算数。
     * 哪一种都行，但是钱只动一次，账要平。
     */
    @Test
    void aLiveStreamThatIsSettlingAtTheSameMoment() throws Exception {
        Map<String, Integer> seen = new TreeMap<>();
        int rounds = Integer.getInteger("rounds", 100);
        for (int i = 0; i < rounds; i++) {
            oneMemberAndOneProvider();
            String rid = reserved(true);
            UpstreamAttempt call = recorder.prepare(rid, 1, provider);
            spoke(rid, 37);
            jdbc.update("update requests set replay_enabled=0 where request_id=?", rid); // legacy race
            long late = (i % 25 - 8) * 400_000L;                              // 恢复任务比那边早出发 3 毫秒，到晚出发 6 毫秒，挨个试
            Races.run(2, who -> {
                long go = System.nanoTime() + (who == 0 ? late : -late);
                while (System.nanoTime() < go) {
                    Thread.onSpinWait();
                }
                if (who == 0) {
                    recovery.finish(rid);
                } else {
                    answered(call);
                    settlementService.settle(rid, new BigDecimal("0.000089"), "REPORTED", 40, null);
                }
                return true;
            });
            RequestTicket t = ticket(rid);
            boolean reported = "REPORTED".equals(t.getUsageSource());
            assertThat(t.getState()).isEqualTo(reported ? "SUCCEEDED" : "FAILED");
            assertMoney(reported ? new BigDecimal("0.000089") : BigDecimal.ZERO);
            seen.merge(t.getStateReason() == null ? "after" : reported ? "between" : "before", 1, Integer::sum);
        }
        System.out.println("RACE " + seen);
        assertThat(seen).containsKeys("before", "between");
    }

    // ---------- 挑哪些单 ----------

    @Test
    void onlyTheDeadOnesArePicked() {
        String leftBehind = reserved(false);
        String leftBehindInFlight = reserved(true);
        recorder.prepare(leftBehindInFlight, 1, provider);
        String leftBehindButFinished = reserved(false);
        settlementService.release(leftBehindButFinished, "NO_ROUTE");
        LocalDateTime bornAt = ticketMapper.now();
        String fresh = reserved(false);
        jdbc.update("update requests set created_at = ? - interval 1 second where user_id = ? and request_id <> ?", bornAt, userId, fresh);

        assertThat(ticketMapper.dead(bornAt, 900)).contains(leftBehind, leftBehindInFlight).doesNotContain(leftBehindButFinished, fresh);
        assertThat(ticketMapper.dead(null, 900)).as("好几台网关的时候，只看建了多久").doesNotContain(leftBehind, leftBehindInFlight, fresh);

        jdbc.update("update requests set created_at = now(3) - interval 890 second where request_id = ?", leftBehind);
        jdbc.update("update requests set created_at = now(3) - interval 910 second where request_id = ?", fresh);
        assertThat(ticketMapper.dead(null, 900)).contains(fresh).doesNotContain(leftBehind);
    }
}
