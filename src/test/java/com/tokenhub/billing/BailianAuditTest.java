package com.tokenhub.billing;

import com.tokenhub.common.BizException;
import com.tokenhub.common.Ulid;
import com.tokenhub.entity.User;
import com.tokenhub.service.*;
import com.tokenhub.upstream.AttemptRecorder;
import com.tokenhub.upstream.RouteSelector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class BailianAuditTest {
    @Autowired BailianAudit audits;
    @Autowired StopSettlements settlements;
    @Autowired JdbcTemplate db;
    @Autowired ModelCatalogService models;
    @Autowired UserService users;
    @Autowired ApiKeyService keys;
    @Autowired WalletService wallets;
    @Autowired ReservationService reservations;
    @Autowired AttemptRecorder recorder;
    @Autowired ReconciliationService reconciliation;
    @Autowired ConsoleSessions sessions;
    @Autowired SupplierAccounting accounting;
    @Autowired MockMvc mvc;

    private static final String API="/api/admin/reconciliation/bailian-";
    private final String request=UUID.randomUUID().toString();
    private User member;
    private long provider;
    private String rid,attempt;

    @BeforeEach void stage() {
        long tag=System.nanoTime();
        member=users.create("qa_"+tag,null);
        wallets.grant(member.getId(),BigDecimal.ONE,"audit-"+tag,null);
        var key=keys.create(member.getId(),"t").entity();
        var model=models.createModel("qa-"+tag,96);
        var price=models.addPricing(model.getId(),BigDecimal.ONE,BigDecimal.TWO);
        var upstream=models.createProvider("qa-"+tag,"https://dashscope.aliyuncs.com/compatible-mode/v1",null);
        provider=upstream.getId();
        var route=models.addRoute(model.getId(),provider,"qwen-flash",10,BigDecimal.ONE,BigDecimal.ONE);
        rid=reservations.reserve(new ReserveCommand(member.getId(),key.getId(),null,new BigDecimal("0.01"),
                model.getId(),price.getId(),100,96,true)).getRequestId();
        var call=recorder.prepare(rid,1,new RouteSelector.Selected(route,upstream));
        attempt=call.getAttemptId();
        call.setProviderResponseId("chatcmpl-"+request);
        recorder.stopped(call,"CLIENT_STOP");
        db.update("""
            update requests set state_reason='AWAITING_USAGE',stop_at=now(3),delivered_tokens=1,
              settle_by=now(3)+interval 120 second where request_id=?
            """,rid);
        db.update("""
            insert into stop_settlements(request_id,attempt_id,fallback_input,fallback_output,cached_input_price)
            values(?,?,15,1,0.25)
            """,rid,attempt);
    }

    private ObjectNode entry(int output) {
        var n=new JsonMapper().createObjectNode();
        n.put("providerId",provider).put("request_id",request).put("status_code",200).put("model","qwen-flash");
        n.putObject("usage").put("input_tokens",31).put("output_tokens",output).put("total_tokens",31+output)
                .putObject("prompt_tokens_details").put("cached_tokens",0);
        return n;
    }

    private String auth(User user) {
        String pass=Ulid.next();
        sessions.setPassword(user.getId(),pass);
        return "Bearer "+sessions.login(user.getUsername(),pass).token();
    }

    @Test void importChatAuditWithoutInvoiceThenSettleExactlyOnce() throws Exception {
        var admin=auth(users.create("qa_admin_"+System.nanoTime(),"ADMIN"));
        var body=entry(16).toString();
        mvc.perform(get(API+"pending").param("providerId",""+provider).header("Authorization",admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].requestId").value(request));
        mvc.perform(post(API+"audit").header("Authorization",admin).contentType("application/json").content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(false));
        assertThat(audits.pending(provider)).isEmpty();
        assertThat(wallets.get(member.getId()).getBalance()).isEqualByComparingTo("1");
        assertThat(settlements.resolve(rid)).isTrue();
        assertThat(settlements.resolve(rid)).isFalse();
        mvc.perform(post(API+"audit").header("Authorization",admin).contentType("application/json").content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(true));
        assertThat(db.queryForObject("select count(*) from provider_statements where attempt_id=?",Integer.class,attempt)).isZero();
        assertThat(db.queryForObject("select billed_output_tokens from requests where request_id=?",Integer.class,rid)).isEqualTo(16);
        assertThat(db.queryForObject("select -amount from wallet_ledger where idem_key=?",BigDecimal.class,"charge:"+rid))
                .isEqualByComparingTo("0.000063");
        assertThat(reconciliation.run(member.getId()).ok()).isTrue();
    }

    @Test void rawRequestIdAndStatusZeroUseRecordedCacheRateAndOptionalInvoice() {
        db.update("update upstream_attempts set provider_response_id=? where attempt_id=?",request,attempt);
        var item=entry(8).put("status_code","0").put("amount","0.000012");
        ((ObjectNode)item.path("usage").path("prompt_tokens_details")).put("cached_tokens",12);
        assertThat(audits.submit(item,member.getId()).replayed()).isFalse();
        assertThat(audits.submit(item,member.getId()).replayed()).isTrue();
        assertThat(settlements.resolve(rid)).isTrue();
        assertThat(db.queryForObject("select amount from provider_statements where attempt_id=?",BigDecimal.class,attempt))
                .isEqualByComparingTo("0.000012");
        // 19 ordinary inputs + 12 cached inputs at 0.25 + 8 outputs at 2, divided by one million.
        assertThat(db.queryForObject("select -amount from wallet_ledger where idem_key=?",BigDecimal.class,"charge:"+rid))
                .isEqualByComparingTo("0.000038");
        assertThat(reconciliation.run(member.getId()).ok()).isTrue();
        assertThatThrownBy(()->audits.submit(item.put("amount","0.00002"),member.getId())).isInstanceOf(BizException.class);
    }

    @Test void noCacheFieldMeansUnknownAndConflictingReplayCannotChangeIt() {
        var item=entry(8);
        ((ObjectNode)item.path("usage")).remove("prompt_tokens_details");
        assertThat(audits.submit(item,member.getId()).accepted()).isTrue();
        assertThat(db.queryForObject("select audit_cached from stop_settlements where request_id=?",Integer.class,rid)).isNull();
        assertThatThrownBy(()->audits.submit(entry(8),member.getId())).isInstanceOf(BizException.class);
        assertThatThrownBy(()->audits.submit(entry(9),member.getId())).isInstanceOf(BizException.class);
    }

    @Test void rejectUntrustedCountsAndOtherModels() {
        for (var n:List.of(entry(8).put("status_code",403), entry(8).put("model","glm-4-flashx-250414"),
                entry(8).put("providerId",1.2), entry(0), entry(8).put("request_id","not-a-uuid"))) {
            assertThatThrownBy(()->BailianAudit.parse(n)).isInstanceOf(BizException.class);
        }
        var n=entry(8);
        var usage=(ObjectNode)n.path("usage");
        usage.put("total_tokens",38);
        assertThatThrownBy(()->BailianAudit.parse(n)).isInstanceOf(BizException.class);
        usage.put("total_tokens",39).put("output_tokens",8.2);
        assertThatThrownBy(()->BailianAudit.parse(n)).isInstanceOf(BizException.class);
        usage.put("output_tokens",8);
        ((ObjectNode)usage.path("prompt_tokens_details")).put("cached_tokens",32);
        assertThatThrownBy(()->BailianAudit.parse(n)).isInstanceOf(BizException.class);
    }

    @Test void rejectWrongProviderWrongModelOverLimitAndExpired() {
        for (var n:List.of(entry(8).put("providerId",provider+1),entry(8).put("model","qwen-plus"),entry(97))) {
            assertThatThrownBy(()->audits.submit(n,member.getId())).isInstanceOf(BizException.class);
        }
        db.update("update requests set settle_by=now(3)-interval 1 second where request_id=?",rid);
        assertThatThrownBy(()->audits.submit(entry(8),member.getId())).isInstanceOf(BizException.class);
        assertThat(audits.pending(provider)).isEmpty();
        assertThat(settlements.resolve(rid)).isTrue();
        assertThat(db.queryForObject("select estimate_rule from requests where request_id=?",String.class,rid))
                .isEqualTo("STOP_TEXT");
    }

    @Test void conflictingInvoiceBlocksAudit() {
        var item=new SupplierAccounting.Item(attempt,31,9,"0.000012");
        accounting.record(new SupplierAccounting.Batch(List.of(item)),member.getId());
        assertThatThrownBy(()->audits.submit(entry(8),member.getId())).isInstanceOf(BizException.class);
        assertThat(settlements.resolve(rid)).isFalse();
    }

    @Test void duplicateResponseAliasesCannotBeUsedForDebit() {
        db.update("""
            insert into upstream_attempts(attempt_id,request_id,attempt_no,route_id,provider_id,upstream_model,
                    state,provider_response_id)
            select ?,request_id,2,route_id,provider_id,upstream_model,'FAILED',? from upstream_attempts where attempt_id=?
            """,Ulid.next(),request,attempt);
        assertThatThrownBy(()->audits.submit(entry(8),member.getId())).isInstanceOf(BizException.class);
        assertThat(settlements.resolve(rid)).isFalse();
    }

    @Test void memberCannotQueryOrImportAudit() throws Exception {
        var auth=auth(member);
        mvc.perform(get(API+"pending").param("providerId",""+provider).header("Authorization",auth))
                .andExpect(status().isForbidden());
        mvc.perform(post(API+"audit").contentType("application/json").content(entry(8).toString())
                .header("Authorization",auth)).andExpect(status().isForbidden());
    }
}
