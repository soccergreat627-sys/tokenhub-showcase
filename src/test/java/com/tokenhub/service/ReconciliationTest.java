package com.tokenhub.service;

import com.tokenhub.billing.ProviderMetering;
import com.tokenhub.billing.ReservationService;
import com.tokenhub.billing.ReserveCommand;
import com.tokenhub.billing.SettlementService;
import com.tokenhub.entity.LlmModel;
import com.tokenhub.entity.ModelRoute;
import com.tokenhub.entity.UpstreamAttempt;
import com.tokenhub.entity.UpstreamProvider;
import com.tokenhub.service.ReconciliationService.Check;
import com.tokenhub.service.ReconciliationService.Report;
import com.tokenhub.upstream.AttemptRecorder;
import com.tokenhub.upstream.RouteSelector;
import com.tokenhub.upstream.UpstreamException;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 对账能不能抓到错账：先用真的代码走出一本干净的账，再直接改库弄坏一处，看是不是正好该报的那条报了，别的都不报。
 * 整个测试在一个事务里，跑完就回滚，弄坏的账不会留在库里。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class ReconciliationTest {
    @Autowired ProviderMetering metering;

    private static final BigDecimal HOLD = new BigDecimal("0.01");
    private static final BigDecimal COST = new BigDecimal("0.000137");        // (9×1 + 64×2) / 1e6

    @Autowired com.tokenhub.service.ConsoleSessions sessions;

    private String login(com.tokenhub.entity.User user) {
        String password = com.tokenhub.common.Ulid.next();
        sessions.setPassword(user.getId(),password);
        return sessions.login(user.getUsername(),password).token();
    }

    @Autowired MockMvc mvc;
    @Autowired ReconciliationService reconciliation;
    @Autowired ReservationService reservationService;
    @Autowired SettlementService settlementService;
    @Autowired AttemptRecorder recorder;
    @Autowired ModelCatalogService catalog;
    @Autowired UserService userService;
    @Autowired ApiKeyService apiKeyService;
    @Autowired WalletService walletService;
    @Autowired JdbcTemplate jdbc;

    @Autowired SupplierAccounting supplier;
    @Autowired UsageHistory history;
    @Autowired RequestQueryService requests;
    @Autowired com.tokenhub.upstream.RouteSelector selection;

    private Long userId;
    private com.tokenhub.entity.User member;
    private String paid;                                                      // 成功的单，收了 0.000137
    private String failed;                                                    // 失败的单，没收钱
    private String open;                                                      // 还没跑完的单，占着 0.01

    @BeforeEach
    void oneMemberWithCleanBooks() {
        long tag = System.nanoTime();
        member=userService.create("rc_" + tag, null);
        userId = member.getId();
        walletService.grant(userId, BigDecimal.ONE, "rc-" + tag, null);
        ApiKeyService.CreatedKey key = apiKeyService.create(userId, "t");

        LlmModel model = catalog.createModel("rc-" + tag, 1024);
        Long pricingId = catalog.addPricing(model.getId(), BigDecimal.ONE, BigDecimal.TWO).getId();
        UpstreamProvider provider = catalog.createProvider("rc-" + tag, "http://localhost", null);
        ModelRoute route = catalog.addRoute(model.getId(), provider.getId(), "m", 10, new BigDecimal("0.5"), BigDecimal.ONE);
        RouteSelector.Selected selected = new RouteSelector.Selected(route, provider);
        ReserveCommand command = new ReserveCommand(userId, key.entity().getId(), null, HOLD, model.getId(), pricingId, 100, 64, false);

        paid = reservationService.reserve(command).getRequestId();
        UpstreamAttempt good = recorder.prepare(paid, 1, selected);
        recorder.completed(good, route, new UpstreamResult(null, 9, 64, "r"));
        settlementService.settle(paid, COST);

        failed = reservationService.reserve(command).getRequestId();
        UpstreamAttempt bad = recorder.prepare(failed, 1, selected);
        recorder.failed(bad, UpstreamException.badStatus(provider.getName(), 500, null, null));
        settlementService.release(failed, "UPSTREAM_BAD_STATUS");

        open = reservationService.reserve(command).getRequestId();
        recorder.prepare(open, 1, selected);
    }

    private String attemptId(String rid) {
        return jdbc.queryForObject("select attempt_id from upstream_attempts where request_id=?", String.class, rid);
    }

    @Test
    void supplierImportRequiresIntegerJsonTokensBeforeAnyCoercion() throws Exception {
        String admin=login(userService.create("rc_admin_" + System.nanoTime(), "ADMIN"));
        String path="/api/admin/reconciliation/provider-costs";
        String id=attemptId(paid);
        String payload="""
                {"entries":[{"attemptId":"%s","promptTokens":%s,"completionTokens":%s}]}
                """;
        for (String endpoint:List.of(path,path+"/confirm")) {
            for (String json:List.of(payload.formatted(id,"-0.5","1"), payload.formatted(id,"1","1.9"),
                    payload.formatted(id,"\"1\"","1"), payload.formatted(id,"1","2147483648"))) {
                mvc.perform(post(endpoint).header("Authorization","Bearer "+admin)
                                .contentType("application/json").content(json))
                        .andExpect(status().isBadRequest());
            }
        }
        assertThat(jdbc.queryForObject("select count(*) from provider_statements where attempt_id=?",Integer.class,id)).isZero();
        mvc.perform(post(path+"/confirm").header("Authorization","Bearer "+admin)
                        .contentType("application/json").content(payload.formatted(id,"0","1")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.recorded").value(1));
    }

    @Test
    void failedCallWithPositiveInvoiceAppearsInBothLossesAndPlatformNotice() {
        var invoice = new SupplierAccounting.Item(attemptId(failed),1,0,"0.000010");
        supplier.record(new SupplierAccounting.Batch(List.of(invoice)), userId);
        assertOnlyANotice("PLATFORM_PAID");
        assertThat(supplier.margins(userId).get("losses").toString()).isEqualTo("1");
        assertThat(walletService.get(userId).getBalance()).isEqualByComparingTo(BigDecimal.ONE.subtract(COST));
    }

    @Test
    void failedCallWithZeroInvoiceDoesNotRaisePlatformNotice() {
        var invoice = new SupplierAccounting.Item(attemptId(failed),0,0,"0");
        supplier.record(new SupplierAccounting.Batch(List.of(invoice)), userId);
        assertThat(broken()).isEmpty();
    }

    @Test
    void procurementSnapshotSurvivesPriceChangeAndReplayDoesNotChangeRevenue() {
        jdbc.update("""
            update model_routes set cost_input_per_million=50
            where id=(select route_id from upstream_attempts where request_id=?)
            """, paid);
        var row = new SupplierAccounting.Item(attemptId(paid),9,64,null);
        var batch = new SupplierAccounting.Batch(List.of(row));
        var preview = supplier.compare(batch);
        assertThat(preview.pricedCost()).isEqualTo("0.0000685");
        assertThat(preview.recorded()).isZero();
        assertThat(supplier.record(batch,userId).recorded()).isOne();
        assertThat(supplier.record(batch,userId).replayed()).isOne();
        var report = supplier.margins(userId);
        assertThat(report.get("orders").toString()).isEqualTo("2");
        assertThat(new BigDecimal(report.get("revenue").toString())).isEqualByComparingTo(COST);
        assertThat(new BigDecimal(report.get("comparableMargin").toString())).isEqualByComparingTo("0.0000685");
        assertThat(broken()).isEmpty();
    }

    @Test
    void stoppedAttemptWithValidReportStillContributesKnownProcurementCost() {
        jdbc.update("update upstream_attempts set state='UNKNOWN',error_type='CLIENT_STOP',prompt_tokens=9,completion_tokens=4,cost=0.0000085 where request_id=?",failed);
        var report=supplier.margins(userId);
        @SuppressWarnings("unchecked")
        var rows=(List<java.util.Map<String,Object>>) report.get("items");
        var row=rows.stream().filter(r->failed.equals(r.get("rid"))).findFirst().orElseThrow();
        assertThat(row.get("reports").toString()).isEqualTo("1");
        assertThat(new BigDecimal(row.get("margin").toString())).isEqualByComparingTo("-0.0000085");
        assertThat(report.get("pending").toString()).isEqualTo("0");
    }

    @Test
    void unknownAttemptDoesNotTurnIntoProfitAndInvoiceNeverTouchesWallet() {
        jdbc.update("update upstream_attempts set cost=null,state='UNKNOWN' where request_id=?", paid);
        var before = supplier.margins(userId);
        assertThat(before.get("pending").toString()).isEqualTo("1");
        assertThat(new BigDecimal(before.get("comparableMargin").toString())).isEqualByComparingTo("0");
        var batch = new SupplierAccounting.Batch(List.of(new SupplierAccounting.Item(attemptId(paid),9,64,"0.000200")));
        assertThat(supplier.record(batch,userId).recorded()).isOne();
        var after = supplier.margins(userId);
        assertThat(after.get("pending").toString()).isEqualTo("0");
        assertThat(after.get("losses").toString()).isEqualTo("1");
        assertThat(new BigDecimal(after.get("comparableMargin").toString())).isEqualByComparingTo("-0.000063");
        assertThat(walletService.get(userId).getBalance()).isEqualByComparingTo(BigDecimal.ONE.subtract(COST));
    }

    @Test
    void retriesContributeToCostsOnlyOnceAndModeExcludesOnlyStreaming() {
        jdbc.update("update upstream_attempts set request_id=?,attempt_no=2 where request_id=?",paid,failed);
        var cost = new SupplierAccounting.Batch(List.of(new SupplierAccounting.Item(
                jdbc.queryForObject("select attempt_id from upstream_attempts where request_id=? and attempt_no=2",String.class,paid),2,0,"0.000010")));
        supplier.record(cost,userId);
        var report=supplier.margins(userId);
        assertThat(new BigDecimal(report.get("revenue").toString())).isEqualByComparingTo(COST);
        assertThat(new BigDecimal(report.get("comparableMargin").toString())).isEqualByComparingTo("0.0000585");
        long model=jdbc.queryForObject("select model_id from requests where request_id=?",Long.class,paid);
        var route=selection.candidates(model,true).getFirst();
        catalog.setStreamPolicy(route.provider().getId(),"UNSUPPORTED","CONSERVATIVE");
        assertThat(selection.candidates(model)).hasSize(1);
        org.assertj.core.api.Assertions.assertThatThrownBy(()->selection.candidates(model,true))
                .isInstanceOf(com.tokenhub.common.BizException.class);
    }

    @Test
    void rejectDuplicateItemsAndUnknownAttemptsAndConflictingAmounts() {
        var invoice = new SupplierAccounting.Item(attemptId(paid),1,2,"0.01");
        supplier.record(new SupplierAccounting.Batch(List.of(invoice)), userId);
        for(var entries:List.of(List.of(invoice,invoice),
                List.of(new SupplierAccounting.Item(attemptId(paid),1,2,"0.02")),
                List.of(new SupplierAccounting.Item(com.tokenhub.common.Ulid.next(),1,2,"0.02")),
                List.of(new SupplierAccounting.Item(attemptId(open),1,2,"0.02")))) {
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    ()->supplier.record(new SupplierAccounting.Batch(entries),userId))
                    .isInstanceOf(com.tokenhub.common.BizException.class);
        }
    }

    /** 没通过的那几条，用代号列出来。 */
    @Autowired org.apache.ibatis.session.SqlSession session;
    @Autowired com.tokenhub.mapper.RequestTicketMapper tickets;
    @Autowired com.tokenhub.billing.StopSettlements deferred;

    private List<String> broken() {
        // Fixtures use raw JDBC in the same test transaction. MyBatis cannot see these writes.
        session.clearCache();
        return reconciliation.run(userId).checks().stream().filter(c -> !c.ok()).map(Check::code).toList();
    }

    @Test
    void cleanBooksRaiseNothing() {
        Report report = reconciliation.run(userId);
        assertThat(report.ok()).isTrue();
        assertThat(report.checks()).hasSize(12).allMatch(Check::ok);
        assertThat(report.totals()).containsEntry("wallets", 1L).containsEntry("requests", 3L).containsEntry("archivedRequests", 0L)
                .containsEntry("ledgerEntries", 2L).containsEntry("upstreamCalls", 3L).containsEntry("tooOldToCheckCalls", 0L);
    }

    private void linkStoppedAttempt(String rid) {
        jdbc.update("update upstream_attempts set state='UNKNOWN',error_type='CLIENT_STOP',ended_at=now(3) where request_id=?",rid);
        jdbc.update("insert into stop_settlements(request_id,attempt_id,fallback_input,fallback_output) values (?,?,5,3)",rid,attemptId(rid));
    }

    @Test
    void pendingStopShowsTheDeadlineButNoChargeAndDoesNotCountAsGenerating() {
        jdbc.update("""
            update requests set is_stream=1,state_reason='AWAITING_USAGE',stop_at=now(3),
                delivered_tokens=3,settle_by=now(3)+interval 120 second where request_id=?
            """,open);
        linkStoppedAttempt(open);
        var pending = history.mine(userId, java.util.Map.of("billing","待核账","q","待核账"));
        assertThat(pending.items()).singleElement().satisfies(row -> {
            assertThat(row).containsEntry("rid",open).containsEntry("charged",null);
            assertThat((String)row.get("settleBy")).endsWith("Z");
        });
        assertThat(pending.summary()).containsEntry("pending",1L).containsEntry("awaitingUsage",1L);
        assertThat(history.mine(userId, java.util.Map.of("q","生成中")).items()).isEmpty();
        assertThat(requests.detail(open).settleBy()).isNotNull();
        assertThat(broken()).isEmpty();
    }

    @Test
    void onlyAnIsolatedClosedMinuteMaySupplyTotalUnitsAndNoSplit() {
        jdbc.update("""
            update requests set is_stream=1,state_reason='AWAITING_USAGE',stop_at=now(3),
                delivered_tokens=3,settle_by=now(3)+interval 120 second where request_id=?
            """,open);
        linkStoppedAttempt(open);
        long start=jdbc.queryForObject("select floor(unix_timestamp()/60)*60-180",Long.class);
        jdbc.update("""
            update upstream_attempts set provider_response_id='single',upstream_model='glm-4-flashx-250414',
              quoted_input=0.1,quoted_output=0.1,started_at=from_unixtime(?),ended_at=from_unixtime(?)
              where request_id=?
            """,start+5,start+9,open);
        var evidence=new com.tokenhub.billing.StopEvidence(jdbc,tickets,supplier,true,metering);
        var item=new com.tokenhub.billing.StopEvidence.Isolated(attemptId(open),"single",
                "glm-4-flashx-250414",start,1,73,"0.0000073",true);
        var disabled=new com.tokenhub.billing.StopEvidence(jdbc,tickets,supplier,false,metering);
        org.assertj.core.api.Assertions.assertThatThrownBy(()->disabled.isolated(item,userId))
                .isInstanceOf(com.tokenhub.common.BizException.class);
        jdbc.update("update upstream_attempts set started_at=from_unixtime(?),ended_at=from_unixtime(?) where request_id=?",
                start+20,start+22,paid);
        org.assertj.core.api.Assertions.assertThatThrownBy(()->evidence.isolated(item,userId))
                .isInstanceOf(com.tokenhub.common.BizException.class);
        jdbc.update("update upstream_attempts set started_at=now(3),ended_at=now(3) where request_id=?",paid);
        assertThat(evidence.isolated(item,userId).replayed()).isFalse();
        assertThat(evidence.isolated(item,userId).replayed()).isTrue();
        assertThat(deferred.resolve(open)).isTrue();
        assertThat(deferred.resolve(open)).isFalse();
        assertThat(broken()).isEmpty();
        var receipt=history.receipt(userId,open);
        assertThat(receipt).containsEntry("inputTokens",null).containsEntry("outputTokens",null);
        assertThat(receipt.get("totalOnlyTokens").toString()).isEqualTo("73");
        assertThat(new BigDecimal(receipt.get("charged").toString())).isEqualByComparingTo("0.000073");
        assertThat(new BigDecimal(supplier.margins(userId).get("knownCost").toString()))
                .isGreaterThanOrEqualTo(new BigDecimal("0.0000073"));
    }

    private void exactStop(String rule) {
        jdbc.update("""
            update requests set is_stream=1,state_reason='CLIENT_STOP',stop_at=now(3),
                estimate_rule=?,delivered_tokens=3,billed_input_tokens=9,billed_output_tokens=64
             where request_id=?
            """,rule,paid);
        linkStoppedAttempt(paid);
        jdbc.update("update stop_settlements set evidence=? where request_id=?",rule.substring(5),paid);
    }

    @Test
    void finalReceiptCanExceedDeliveredCountButCannotDisagreeWithBilledUnits() {
        exactStop("STOP_RECEIPT");
        assertThat(broken()).isEmpty();
        var receipt = history.receipt(userId,paid);
        assertThat(receipt.get("inputTokens").toString()).isEqualTo("9");
        assertThat(receipt.get("outputTokens").toString()).isEqualTo("64");
        jdbc.update("update upstream_attempts set completion_tokens=63 where request_id=?",paid);
        assertThat(broken()).containsExactly("ONE_ANSWER");
    }

    @Test
    void stoppedStatementMustBeAnInvoiceWithTheSameUnitsAndAttempt() {
        exactStop("STOP_STATEMENT");
        jdbc.update("update upstream_attempts set prompt_tokens=null,completion_tokens=null,cost=null where request_id=?",paid);
        assertThat(broken()).containsExactly("ONE_ANSWER");
        jdbc.update("""
            insert into provider_statements(attempt_id,prompt_tokens,completion_tokens,amount,basis,recorded_by)
            values(?,9,64,0.0000685,'INVOICE',?)
            """,attemptId(paid),userId);
        assertThat(broken()).isEmpty();
        var receipt = history.receipt(userId,paid);
        assertThat(receipt.get("inputTokens").toString()).isEqualTo("9");
        assertThat(receipt.get("outputTokens").toString()).isEqualTo("64");
        jdbc.update("update stop_settlements set evidence=null where request_id=?",paid);
        assertThat(broken()).containsExactly("ONE_ANSWER");
        jdbc.update("update stop_settlements set evidence='STATEMENT' where request_id=?",paid);
        jdbc.update("update provider_statements set basis='QUOTED_USAGE' where attempt_id=?",attemptId(paid));
        assertThat(broken()).containsExactly("ONE_ANSWER");
        jdbc.update("update provider_statements set basis='INVOICE',prompt_tokens=10 where attempt_id=?",attemptId(paid));
        assertThat(broken()).containsExactly("ONE_ANSWER");
        jdbc.update("update provider_statements set prompt_tokens=9 where attempt_id=?",attemptId(paid));
        jdbc.update("update stop_settlements set attempt_id=? where request_id=?",attemptId(failed),paid);
        assertThat(broken()).contains("ONE_ANSWER");
    }

    @Test
    void verifiedTotalUsesLowerPriceAndNeverInventsAnInputOutputSplit() {
        jdbc.update("""
            update requests set is_stream=1,state_reason='CLIENT_STOP',stop_at=now(3),
                estimate_rule='STOP_TOTAL',usage_source='ESTIMATED',delivered_tokens=3,est_prompt_tokens=5
             where request_id=?
            """,paid);
        linkStoppedAttempt(paid);
        jdbc.update("update upstream_attempts set prompt_tokens=null,completion_tokens=null,cost=null where request_id=?",paid);
        jdbc.update("update stop_settlements set evidence='TOTAL',total_tokens=73,total_paid=0.0000365 where request_id=?",paid);
        jdbc.update("update wallet_ledger set amount=-0.000073 where idem_key=?","charge:"+paid);
        jdbc.update("update user_wallets set balance=0.999927 where user_id=?",userId);
        assertThat(broken()).isEmpty();
        var receipt = history.receipt(userId,paid);
        assertThat(receipt).containsEntry("inputTokens",null).containsEntry("outputTokens",null);
        assertThat(receipt.get("totalOnlyTokens").toString()).isEqualTo("73");
        assertThat(requests.detail(paid).totalOnlyTokens()).isEqualTo(73);
        var summary = history.mine(userId,java.util.Map.of()).summary();
        assertThat(summary.get("inputTokens").toString()).isEqualTo("0");
        assertThat(summary.get("outputTokens").toString()).isEqualTo("0");
        assertThat(summary.get("totalOnlyTokens").toString()).isEqualTo("73");
        jdbc.update("update stop_settlements set total_tokens=72 where request_id=?",paid);
        assertThat(broken()).containsExactly("CHARGE_AMOUNT");
    }

    @Test
    void wrongEntryTypeCannotMasqueradeAsPayment() {
        jdbc.update("update wallet_ledger set entry_type='GRANT' where idem_key=?", "charge:"+paid);
        assertThat(broken()).contains("CHARGE_PER_SUCCESS");
    }

    private void fractionalPriceOrder() {
        jdbc.update("""
            update model_pricing p join requests r on r.pricing_id=p.id
            set p.input_per_million=1.000001,p.output_per_million=2.000001 where r.request_id=?
            """,paid);
        jdbc.update("update wallet_ledger set amount=-0.000137000073 where idem_key=?","charge:"+paid);
        jdbc.update("update user_wallets set balance=0.999862999927 where user_id=?",userId);
    }

    @Test
    void fractionalPricesAreExactDownToTheLastDecimal() {
        fractionalPriceOrder();
        assertThat(broken()).isEmpty();
    }

    @Test
    void lastDecimalMismatchIsDetected() {
        fractionalPriceOrder();
        jdbc.update("update wallet_ledger set amount=amount+0.000000000001 where idem_key=?","charge:"+paid);
        jdbc.update("update user_wallets set balance=balance+0.000000000001 where user_id=?",userId);
        assertThat(broken()).containsExactly("CHARGE_AMOUNT");
    }

    @Test
    void receiptHasOneOwnerAndExactAmounts() throws Exception {
        String path="/api/me/requests/"+paid;
        mvc.perform(get(path).header("Authorization","Bearer "+ login(member)))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().exists("X-Gateway-Node"))
                .andExpect(jsonPath("$.attemptId").value(attemptId(paid)))
                .andExpect(jsonPath("$.attemptNo").value(1))
                .andExpect(jsonPath("$.releasedAmount").value("0.009863000000"))
                .andExpect(jsonPath("$.providerResponseId").doesNotExist())
                .andExpect(jsonPath("$.reservedAt").exists())
                .andExpect(jsonPath("$.charged").value("0.000137000000"))
                .andExpect(jsonPath("$.available").value("0.989863000000"))
                .andExpect(jsonPath("$.reserved").value("0.010000000000"))
                .andExpect(jsonPath("$.inputTokens").value(9))
                .andExpect(jsonPath("$.outputTokens").value(64));
        var other=userService.create("rc_other_"+System.nanoTime(),null);
        String theirKey=login(other);
        mvc.perform(get(path).header("Authorization","Bearer "+theirKey)).andExpect(status().isNotFound());
    }

    @Test
    void memberHistoryShowsAllOwnReceiptsWithAnIndependentSummaryAndCursor() throws Exception {
        String token = "Bearer " + login(member);
        mvc.perform(get("/api/me/usage").header("Authorization",token).param("size","1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.nextCursor").value(open))
                .andExpect(jsonPath("$.items[0].rid").value(open))
                .andExpect(jsonPath("$.items[0].username").doesNotExist())
                .andExpect(jsonPath("$.items[0].keyName").value("t"))
                .andExpect(jsonPath("$.summary.total").value(3))
                .andExpect(jsonPath("$.summary.settled").value(1))
                .andExpect(jsonPath("$.summary.free").value(1))
                .andExpect(jsonPath("$.summary.pending").value(1))
                .andExpect(jsonPath("$.summary.charged").value("0.000137000000"))
                .andExpect(jsonPath("$.summary.inputTokens").value(9))
                .andExpect(jsonPath("$.summary.outputTokens").value(64));
        mvc.perform(get("/api/me/usage").header("Authorization",token).param("cursor",open))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].rid").value(failed))
                .andExpect(jsonPath("$.items[1].rid").value(paid))
                .andExpect(jsonPath("$.summary.total").value(3))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());
        mvc.perform(get("/api/me/requests").header("Authorization",token))
                .andExpect(status().isOk()).andExpect(jsonPath("$[2].rid").value(paid));
    }

    @Test
    void memberUsageIsOwnerScopedEvenWhenFilteringByARealForeignRequestOrExporting() throws Exception {
        String token="Bearer " + login(userService.create("hist_"+System.nanoTime(),null));
        mvc.perform(get("/api/me/usage").header("Authorization",token)
                        .param("q",paid).param("export","true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0))
                .andExpect(jsonPath("$.summary.total").value(0));
        mvc.perform(get("/api/me/usage").header("Authorization",token).param("userId",userId.toString()))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/admin/usage").header("Authorization",token))
                .andExpect(status().isForbidden());
        String admin="Bearer "+login(userService.create("hist_mgr_"+System.nanoTime(),"ADMIN"));
        mvc.perform(get("/api/admin/usage").header("Authorization",admin).param("username",member.getUsername())
                        .param("source","REPORTED").param("key","t").param("export","true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.summary.total").value(1))
                .andExpect(jsonPath("$.items[0].username").value(member.getUsername()))
                .andExpect(jsonPath("$.items[0].attempts").value(1));
    }

    @Test
    void usageFiltersAreLiteralAndTimestampsUseAnExclusiveUpperBound() throws Exception {
        String token="Bearer "+login(member);
        mvc.perform(get("/api/me/usage").header("Authorization",token).param("q","%_"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.summary.total").value(0));
        mvc.perform(get("/api/me/usage").header("Authorization",token)
                        .param("billing","未扣款").param("q","未扣款").param("mode","once"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].rid").value(failed))
                .andExpect(jsonPath("$.summary.total").value(1));
        String time=jdbc.queryForObject("select date_format(created_at,'%Y-%m-%dT%H:%i:%s.%fZ') from requests where request_id=?",
                String.class,paid);
        mvc.perform(get("/api/me/usage").header("Authorization",token).param("until",time))
                .andExpect(status().isOk()).andExpect(jsonPath("$.summary.total").value(0));
        mvc.perform(get("/api/me/usage").header("Authorization",token).param("from",time))
                .andExpect(status().isOk()).andExpect(jsonPath("$.summary.total").value(3));
        mvc.perform(get("/api/me/usage").header("Authorization",token).param("until",time).param("from",time))
                .andExpect(status().isBadRequest());
        for(String name:List.of("cursor","size","source","mode","state","scope","billing","from","export")) {
            mvc.perform(get("/api/me/usage").header("Authorization",token).param(name,"x?"))
                    .andExpect(status().isBadRequest());
        }
    }

    @Test
    void archivedOrdersAreVisibleByDefaultAndArchiveFilteringPrecedesPagination() {
        UsageHistory service=new UsageHistory(jdbc,java.util.Set.of(failed,open));
        var all=service.mine(userId,java.util.Map.of());
        assertThat(all.items()).hasSize(3);
        assertThat(all.items().getFirst()).containsEntry("testRun",true);
        assertThat(all.summary().get("archived")).isEqualTo(2L);
        assertThat(service.archivedCount(userId)).isEqualTo(2L);
        assertThat(service.archivedCount(null)).isEqualTo(2L);
        assertThat(service.archivedCount(-1L)).isZero();
        var normal=service.mine(userId,java.util.Map.of("scope","normal","size","1"));
        assertThat(normal.items()).singleElement().satisfies(row->assertThat(row).containsEntry("rid",paid));
        assertThat(normal.nextCursor()).isNull();
        var history=service.mine(userId,java.util.Map.of("scope","archive","export","true"));
        assertThat(history.items()).hasSize(2);
        assertThat(history.summary().get("charged")).isEqualTo("0.000000000000");
    }

    @Test
    void failedAttemptsAndExtraCompletionRowsDoNotDuplicateUserCharges() {
        jdbc.update("""
            insert into upstream_attempts(attempt_id,request_id,attempt_no,provider_id,route_id,upstream_model,state,prompt_tokens,completion_tokens)
            select ?,request_id,2,provider_id,route_id,upstream_model,'COMPLETED',9,64 from upstream_attempts where request_id=?
            """,com.tokenhub.common.Ulid.next(),paid);
        var history=new UsageHistory(jdbc,java.util.Set.of()).mine(userId,java.util.Map.of());
        assertThat(history.items()).hasSize(3);
        assertThat(history.summary().get("charged")).isEqualTo("0.000137000000");
    }

    // ---------- 钱包 ----------

    @Test
    void balanceChangedWithoutALedgerEntry() {
        jdbc.update("update user_wallets set balance = balance + 1 where user_id = ?", userId);
        Report report = reconciliation.run(userId);
        assertThat(report.ok()).isFalse();
        assertThat(report.checks()).filteredOn(c -> !c.ok()).singleElement().satisfies(c -> {
            assertThat(c.code()).isEqualTo("BALANCE");
            assertThat(c.rows().getFirst()).containsEntry("userId", userId)       // 错在谁身上、两边各是多少，都说清楚
                    .containsEntry("balance", "1.999863000000").containsEntry("ledgerTotal", "0.999863000000");
        });
    }

    @Test
    void holdNotGivenBack() {
        jdbc.update("update user_wallets set reserved = reserved + 0.01 where user_id = ?", userId);
        assertThat(broken()).containsExactly("RESERVED");
    }

    @Test
    void moreHeldThanTheBalance() {
        jdbc.update("update requests set hold_amount = 5 where request_id = ?", open);
        jdbc.update("update user_wallets set reserved = 5 where user_id = ?", userId);
        assertThat(broken()).containsExactly("OVERDRAWN");
    }

    @Test
    void walletGone() {
        jdbc.update("delete from user_wallets where user_id = ?", userId);
        assertThat(broken()).containsExactly("BALANCE", "RESERVED");
    }

    // ---------- 流水 ----------

    @Test
    void ledgerEntryLost() {
        jdbc.update("delete from wallet_ledger where idem_key = ?", "charge:" + paid);
        assertThat(broken()).containsExactly("BALANCE", "CHARGE_PER_SUCCESS");
    }

    @Test
    void chargedTheWrongMember() {
        Long other = userService.create("rc_other_" + System.nanoTime(), null).getId();
        jdbc.update("update wallet_ledger set user_id = ? where idem_key = ?", other, "charge:" + paid);
        assertThat(broken()).containsExactly("BALANCE", "CHARGE_PER_SUCCESS");
    }

    /** 钱包和流水一起少收了一半，这两张表自己对是对得上的，得拿用量和价格重新算一遍才看得出来。 */
    @Test
    void chargedTheWrongAmount() {
        jdbc.update("update wallet_ledger set amount = -0.0000685 where idem_key = ?", "charge:" + paid);
        jdbc.update("update user_wallets set balance = balance + 0.0000685 where user_id = ?", userId);
        assertThat(broken()).containsExactly("CHARGE_AMOUNT");
    }

    /** 失败的单被收了钱；或者流水里凭空多一条，根本没有这张单。钱包都跟着扣了。 */
    @Test
    void chargedForNothing() {
        for (String requestId : List.of(failed, "01NOSUCHREQUEST00000000000")) {
            jdbc.update("insert into wallet_ledger (user_id, entry_type, amount, idem_key) values (?, 'CHARGE', -0.001, ?)", userId, "charge:" + requestId);
            jdbc.update("update user_wallets set balance = balance - 0.001 where user_id = ?", userId);
        }
        Report report = reconciliation.run(userId);
        assertThat(report.checks()).filteredOn(c -> !c.ok()).singleElement().satisfies(c -> {
            assertThat(c.code()).isEqualTo("SUCCESS_PER_CHARGE");
            assertThat(c.rows()).extracting(r -> r.get("state")).containsExactly("FAILED", null);
        });
    }

    // ---------- 调用记录 ----------

    @Test
    void successWithoutAnyCallOnRecord() {
        jdbc.update("delete from upstream_attempts where request_id = ?", paid);
        assertThat(broken()).containsExactly("ONE_ANSWER");
    }

    @Test
    void twoAnswersForOneRequest() {
        jdbc.update("""
                insert into upstream_attempts (attempt_id, request_id, attempt_no, route_id, provider_id, upstream_model, state, prompt_tokens, completion_tokens)
                select concat('X', substring(attempt_id, 2)), request_id, 2, route_id, provider_id, upstream_model, state, prompt_tokens, completion_tokens
                  from upstream_attempts where request_id = ?""", paid);
        assertThat(broken()).containsExactly("ONE_ANSWER");
    }

    // ---------- 提醒：账没错，但是该有人看一眼 ----------

    private void assertOnlyANotice(String code) {
        Report report = reconciliation.run(userId);
        assertThat(report.checks()).filteredOn(c -> !c.ok()).extracting(Check::code).containsExactly(code);
        assertThat(report.ok()).isTrue();
    }

    @Test
    void aRequestThatNeverFinished() {
        jdbc.update("update requests set created_at = now(3) - interval 16 minute where request_id = ?", open);
        assertOnlyANotice("STUCK");
    }

    /** 上游可能收了我们的钱，但没有成员付：说不清的、结果没记上的、答完了但单子没成的。 */
    @Test
    void callsThePlatformMayHaveToPayFor() {
        jdbc.update("update upstream_attempts set state = 'UNKNOWN', error_type = 'TIMEOUT', cost = null where request_id = ?", failed);
        assertOnlyANotice("PLATFORM_PAID");
        var row = platformCostGroup();
        assertThat(row.get("requestId")).isEqualTo(failed);
        assertThat(row.get("username")).isNotNull();
        assertThat(row.get("cost")).isNull();
    }

    private java.util.Map<String, Object> platformCostGroup() {
        var rows = reconciliation.run(userId).checks().stream()
                .filter(c -> c.code().equals("PLATFORM_PAID")).findFirst().orElseThrow().rows();
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    @Test
    void mixedUnknownCostsDoNotLookLikeACompleteInvoiceOrOneOrder() {
        jdbc.update("update upstream_attempts set state='UNKNOWN',error_type='BROKEN',cost=null where request_id=?", failed);
        jdbc.update("update upstream_attempts set state='UNKNOWN',error_type='BROKEN',cost=0.000010 where request_id=?", open);
        var row = platformCostGroup();
        assertThat(row.get("calls")).isEqualTo(2L);
        assertThat(row.get("cost")).isNull();
        assertThat(row.get("requestId")).isNull();
    }

    @Test
    void theHoldWasTooSmall() {
        jdbc.update("update requests set hold_amount = 0.0001 where request_id = ?", paid);
        jdbc.update("update wallet_ledger set amount = -0.0001 where idem_key = ?", "charge:" + paid);
        jdbc.update("update user_wallets set balance = 0.9999 where user_id = ?", userId);
        assertOnlyANotice("UNDER_HELD");
    }

    // ---------- 按估算收的单：流式说了一半断了，上游没报用量，按我们自己数的收 ----------

    /** 把那张成功的单改成"说了一半"：估的输入 5，发出去 3 个，收 (5×1 + 3×2) / 1e6。上游收没收我们的钱，说不清。 */
    private void thePaidOneWasCutOffMidway() {
        jdbc.update("update requests set usage_source = 'ESTIMATED', est_prompt_tokens = 5, delivered_tokens = 3, state_reason = 'UPSTREAM_BROKEN' where request_id = ?", paid);
        jdbc.update("update upstream_attempts set state = 'UNKNOWN', error_type = 'BROKEN', prompt_tokens = null, completion_tokens = null, cost = null where request_id = ?", paid);
        jdbc.update("update wallet_ledger set amount = -0.000011 where idem_key = ?", "charge:" + paid);
        jdbc.update("update user_wallets set balance = 0.999989 where user_id = ?", userId);
    }

    @Test
    void anEstimatedChargeIsCleanToo() {
        thePaidOneWasCutOffMidway();
        assertThat(broken()).isEmpty();                                       // 这次调用成员付过钱了，连提醒都不该有
    }

    /** 断流保留交付计数，失败单无扣款是正常的。 */
    @Test
    void wordsWereGivenButTheRequestIsMarkedFailed() {
        jdbc.update("update requests set is_stream = 1, state_reason = 'UPSTREAM_BROKEN', delivered_tokens = 120 where request_id = ?", failed);
        assertThat(broken()).isEmpty();
    }

    @Test
    void anEstimateAboveTheHoldIsANoticeToo() {
        thePaidOneWasCutOffMidway();
        jdbc.update("update requests set hold_amount = 0.00001 where request_id = ?", paid);   // 该收 0.000011，只占了 0.00001
        jdbc.update("update wallet_ledger set amount = -0.00001 where idem_key = ?", "charge:" + paid);
        jdbc.update("update user_wallets set balance = 0.99999 where user_id = ?", userId);
        assertOnlyANotice("UNDER_HELD");
    }

    @Test
    void anEstimateIsCheckedAgainstOurOwnCount() {
        thePaidOneWasCutOffMidway();
        jdbc.update("update requests set delivered_tokens = 4 where request_id = ?", paid);   // 发了 4 个，只收了 3 个的钱
        assertThat(broken()).containsExactly("CHARGE_AMOUNT");
    }

    /** 上游明明报了用量，就不该按估算收；一次调用都没有，也不对。 */
    @Test
    void anEstimateNeedsACallThatNeverReportedUsage() {
        thePaidOneWasCutOffMidway();
        jdbc.update("update upstream_attempts set state = 'COMPLETED', prompt_tokens = 9, completion_tokens = 64 where request_id = ?", paid);
        assertThat(broken()).containsExactly("ONE_ANSWER");
        jdbc.update("delete from upstream_attempts where request_id = ?", paid);
        assertThat(broken()).containsExactly("ONE_ANSWER");
    }

    /** 第一家没开口就断了，第二家说到一半断了：成员付的是第二家那次，第一家那次还得提醒。 */
    @Test
    void theMemberOnlyPaidForTheLastCall() {
        thePaidOneWasCutOffMidway();
        jdbc.update("""
                insert into upstream_attempts (attempt_id, request_id, attempt_no, route_id, provider_id, upstream_model, state, error_type)
                select concat('X', substring(attempt_id, 2)), request_id, 2, route_id, provider_id, upstream_model, state, error_type
                  from upstream_attempts where request_id = ?""", paid);
        assertOnlyANotice("PLATFORM_PAID");
        assertThat(reconciliation.run(userId).checks()).filteredOn(c -> !c.ok()).singleElement()
                .satisfies(c -> assertThat(c.rows()).singleElement().satisfies(row -> assertThat(row).containsEntry("calls", 1L)));
    }

    /** 后来调了价，老单还是按当时的价格对，不能误报。 */
    @Test
    void aNewPriceDoesNotTouchOldRequests() {
        Long modelId = jdbc.queryForObject("select model_id from requests where request_id = ?", Long.class, paid);
        catalog.addPricing(modelId, BigDecimal.TEN, BigDecimal.TEN);
        assertThat(broken()).isEmpty();
    }

    // ---------- 接口 ----------

    @Test
    void onlyAdminsCanAsk() throws Exception {
        String admin = login(userService.create("rc_admin_" + System.nanoTime(), "ADMIN"));
        jdbc.update("update user_wallets set balance = balance + 1 where user_id = ?", userId);

        mvc.perform(get("/api/admin/reconciliation").param("userId", userId.toString()).header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())                                      // 对不上也是 200，结论在 ok 里
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.checks[0].code").value("BALANCE"))
                .andExpect(jsonPath("$.checks[0].rows[0].balance").value("1.999863000000"))
                .andExpect(jsonPath("$.totals.requests").value(3));
        mvc.perform(get("/api/admin/reconciliation").param("userId", "999999999").header("Authorization", "Bearer " + admin))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/admin/reconciliation").param("userId", "abc").header("Authorization", "Bearer " + admin))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/admin/reconciliation").header("Authorization", "Bearer " + login(member)))
                .andExpect(status().isForbidden());
    }
}
