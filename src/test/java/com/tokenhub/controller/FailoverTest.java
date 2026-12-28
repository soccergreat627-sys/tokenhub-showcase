package com.tokenhub.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tokenhub.entity.LedgerEntry;
import com.tokenhub.entity.LlmModel;
import com.tokenhub.entity.ModelRoute;
import com.tokenhub.entity.RequestTicket;
import com.tokenhub.entity.UpstreamAttempt;
import com.tokenhub.entity.User;
import com.tokenhub.entity.Wallet;
import com.tokenhub.mapper.LedgerMapper;
import com.tokenhub.mapper.ModelRouteMapper;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.mapper.UpstreamAttemptMapper;
import com.tokenhub.mapper.WalletMapper;
import com.tokenhub.service.ApiKeyService;
import com.tokenhub.service.ModelCatalogService;
import com.tokenhub.service.UserService;
import com.tokenhub.service.WalletService;
import com.tokenhub.support.FakeUpstream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 换上游：两家假上游 A 和 B，A 优先。不管试了几家，一张单、一笔预留、最多收一次钱。 */
@SpringBootTest
@AutoConfigureMockMvc
class FailoverTest {

    private static final BigDecimal SEED = new BigDecimal("0.01");
    private static final BigDecimal CHARGE = new BigDecimal("0.000137");      // (9×1 + 64×2) / 1e6

    @Autowired org.springframework.jdbc.core.JdbcTemplate db;
    @Autowired com.tokenhub.service.ConsoleSessions sessions;

    private String login(com.tokenhub.entity.User user) {
        String password = com.tokenhub.common.Ulid.next();
        sessions.setPassword(user.getId(),password);
        return sessions.login(user.getUsername(),password).token();
    }

    @Autowired MockMvc mvc;
    @Autowired ModelCatalogService catalog;
    @Autowired UserService userService;
    @Autowired ApiKeyService apiKeyService;
    @Autowired WalletService walletService;
    @Autowired WalletMapper walletMapper;
    @Autowired RequestTicketMapper ticketMapper;
    @Autowired UpstreamAttemptMapper attemptMapper;
    @Autowired ModelRouteMapper routeMapper;
    @Autowired LedgerMapper ledgerMapper;

    private FakeUpstream a;
    private FakeUpstream b;
    private Long userId;
    private String key;

    @BeforeEach
    void twoUpstreamsAndOneMember() throws Exception {
        a = new FakeUpstream();
        b = new FakeUpstream();
        User user = userService.create("fo_" + System.nanoTime(), null);
        userId = user.getId();
        walletService.grant(userId, SEED, "seed-" + userId, "seed");
        key = apiKeyService.create(userId, "t").plaintext();
    }

    @Test
    void aPolicyChangeAppliesEvenToWarmKeys() throws Exception {
        String m = model(new String[]{a.baseUrl(), FakeUpstream.OK_MODEL});
        assertThat(chat(m)).isEqualTo(200);
        assertThat(db.update("update api_keys set require_idempotency=1 where user_id=?",userId)).isOne();
        mvc.perform(request(m)).andExpect(status().isBadRequest());
        mvc.perform(request(m).header("Idempotency-Key","once")).andExpect(status().isOk());
        mvc.perform(request(m).header("Idempotency-Key","once")).andExpect(status().isConflict());
        assertThat(db.update("update api_keys set status='DISABLED' where user_id=?",userId)).isOne();
        mvc.perform(request(m).header("Idempotency-Key","twice")).andExpect(status().isUnauthorized());
    }

    @AfterEach
    void stop() {
        a.close();
        b.close();
    }

    /** 建一个模型，按顺序配好几条路由：第一个参数对最先走。每一对是 {上游地址, 上游那边的模型名}。 */
    private String model(String[]... routes) {
        long tag = System.nanoTime();
        LlmModel model = catalog.createModel("fo-" + tag, 1024);
        catalog.addPricing(model.getId(), new BigDecimal("1"), new BigDecimal("2"));
        for (int i = 0; i < routes.length; i++) {
            Long provider = catalog.createProvider("fo-" + tag + "-" + i, routes[i][0], null).getId();
            ModelRoute route = catalog.addRoute(model.getId(), provider, routes[i][1], (i + 1) * 10);
            route.setCostInputPerMillion(new BigDecimal("0.5"));              // 进价是卖价的一半
            route.setCostOutputPerMillion(new BigDecimal("1"));
            routeMapper.updateById(route);
        }
        return model.getName();
    }

    private MockHttpServletRequestBuilder request(String model) {
        return request(model, false);
    }

    private MockHttpServletRequestBuilder request(String model, boolean stream) {
        return post("/v1/chat/completions").header("Authorization", "Bearer " + key).contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"" + model + "\",\"stream\":" + stream + ",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}],\"max_tokens\":64}");
    }

    private int chat(String model) throws Exception {
        return mvc.perform(request(model)).andReturn().getResponse().getStatus();
    }

    private RequestTicket onlyTicket() {
        List<RequestTicket> tickets = ticketMapper.selectList(new LambdaQueryWrapper<RequestTicket>().eq(RequestTicket::getUserId, userId));
        assertThat(tickets).hasSize(1);                                       // 不管试了几家，都只有一张单
        return tickets.getFirst();
    }

    private List<UpstreamAttempt> attempts() {
        return attemptMapper.selectList(new LambdaQueryWrapper<UpstreamAttempt>()
                .eq(UpstreamAttempt::getRequestId, onlyTicket().getRequestId()).orderByAsc(UpstreamAttempt::getAttemptNo));
    }

    private void assertMoney(BigDecimal expectedCharge) {
        Wallet w = walletMapper.selectById(userId);
        assertThat(w.getBalance()).isEqualByComparingTo(SEED.subtract(expectedCharge));
        assertThat(w.getReserved()).isEqualByComparingTo("0");
        long charges = ledgerMapper.selectCount(new LambdaQueryWrapper<LedgerEntry>()
                .eq(LedgerEntry::getUserId, userId).eq(LedgerEntry::getEntryType, "CHARGE"));
        assertThat(charges).isEqualTo(expectedCharge.signum() == 0 ? 0 : 1);
    }

    @Test
    void firstFailsSecondAnswersAndTheMemberPaysOnce() throws Exception {
        String m = model(new String[]{a.baseUrl(), FakeUpstream.FAIL_MODEL}, new String[]{b.baseUrl(), FakeUpstream.OK_MODEL});

        assertThat(chat(m)).isEqualTo(200);

        assertThat(onlyTicket().getState()).isEqualTo("SUCCEEDED");
        List<UpstreamAttempt> list = attempts();
        assertThat(list).extracting(UpstreamAttempt::getState).containsExactly("FAILED", "COMPLETED");
        assertThat(list.get(0).getHttpStatus()).isEqualTo(500);
        assertThat(list.get(0).getCost()).isEqualByComparingTo("0");
        assertThat(list.get(1).getProviderResponseId()).isEqualTo("chatcmpl-fake");
        assertThat(list.get(1).getCost()).isEqualByComparingTo("0.0000685");   // (9×0.5 + 64×1) / 1e6
        assertMoney(CHARGE);
    }

    @Test
    void adminSeesOneRequestWithItsTwoAttempts() throws Exception {
        String m = model(new String[]{a.baseUrl(), FakeUpstream.FAIL_MODEL}, new String[]{b.baseUrl(), FakeUpstream.OK_MODEL});
        assertThat(chat(m)).isEqualTo(200);
        RequestTicket ticket = onlyTicket();
        String rid = ticket.getRequestId();
        String justBeforeOthers = String.valueOf(ticket.getId() + 1);       // 别的测试可能同时在开单，从自己这张往前看
        String admin = login(userService.create("fo_admin_" + System.nanoTime(), "ADMIN"));

        mvc.perform(get("/api/admin/requests").param("state", "SUCCEEDED").param("cursor", justBeforeOthers).param("size", "1").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].requestId").value(rid))
                .andExpect(jsonPath("$.items[0].model").value(m))
                .andExpect(jsonPath("$.items[0].attempts").value(2))
                .andExpect(jsonPath("$.items[0].charged").value("0.000137000000"));
        mvc.perform(get("/api/admin/requests/" + rid).header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.attemptList[0].state").value("FAILED"))
                .andExpect(jsonPath("$.attemptList[1].state").value("COMPLETED"))
                .andExpect(jsonPath("$.attemptList[1].cost").value("0.000068500000"));
        mvc.perform(get("/api/admin/requests/" + rid.toLowerCase()).header("Authorization", "Bearer " + admin))   // 数据库不分大小写，找得到
                .andExpect(jsonPath("$.charged").value("0.000137000000"));   // 收过钱就得显示收过
        String memberSession = login(userService.create("fo_reader_"+System.nanoTime(),null));
        mvc.perform(get("/api/admin/requests/" + rid).header("Authorization", "Bearer " + memberSession))
                .andExpect(status().isForbidden());                          // 成员看不了
    }

    @Test
    void everyoneFailsAndNothingIsCharged() throws Exception {
        String m = model(new String[]{a.baseUrl(), FakeUpstream.FAIL_MODEL}, new String[]{b.baseUrl(), FakeUpstream.FAIL_MODEL});

        mvc.perform(request(m)).andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error.message").value("the model returned an error"));   // 不告诉成员是哪家上游

        assertThat(onlyTicket().getState()).isEqualTo("FAILED");
        assertThat(attempts().getFirst().getErrorMessage()).endsWith("returned HTTP 500: injected failure");   // 管理员看得到原因
        assertThat(attempts()).extracting(UpstreamAttempt::getState).containsExactly("FAILED", "FAILED");
        assertMoney(BigDecimal.ZERO);
    }

    /** 一家能用的上游都没有：不是网关出错，单子上要写明白，管理员才知道该去看上游。流式的也一样。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void withoutAUsableProviderItIs503AndTheTicketSaysSo(boolean stream) throws Exception {
        mvc.perform(request(model(), stream)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.type").value("no_route"));

        assertThat(onlyTicket().getState()).isEqualTo("FAILED");
        assertThat(onlyTicket().getStateReason()).isEqualTo("NO_ROUTE");
        assertMoney(BigDecimal.ZERO);
    }

    @Test
    void aBadRequestIsNotRetriedElsewhere() throws Exception {
        String m = model(new String[]{a.baseUrl(), FakeUpstream.REJECT_MODEL}, new String[]{b.baseUrl(), FakeUpstream.OK_MODEL});

        mvc.perform(request(m)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value("injected failure"));   // 上游说的原因转给成员，他才知道改哪里

        assertThat(b.requests()).isZero();
        assertThat(attempts()).hasSize(1);
        assertMoney(BigDecimal.ZERO);
    }

    @Test
    void refusedConnectionMovesOn() throws Exception {
        String closed = a.baseUrl();
        a.close();                                                            // 端口没人听了
        String m = model(new String[]{closed, FakeUpstream.OK_MODEL}, new String[]{b.baseUrl(), FakeUpstream.OK_MODEL});

        assertThat(chat(m)).isEqualTo(200);

        UpstreamAttempt first = attempts().getFirst();
        assertThat(first.getErrorType()).isEqualTo("UNREACHABLE");
        assertThat(first.getHttpStatus()).isNull();
        assertMoney(CHARGE);
    }

    /** 上游回了 200，答案却没法用。当它没答好：换下一家，并且记下"说不清它收没收钱"，不能让这一行一直停在 PREPARED。 */
    @ParameterizedTest
    @ValueSource(strings = {FakeUpstream.HTML_MODEL, FakeUpstream.NO_USAGE_MODEL, FakeUpstream.NULL_USAGE_MODEL, FakeUpstream.ZERO_USAGE_MODEL, FakeUpstream.ZERO_OUTPUT_MODEL})
    void aUselessAnswerMovesOnAndIsWrittenDown(String behaviour) throws Exception {
        String m = model(new String[]{a.baseUrl(), behaviour}, new String[]{b.baseUrl(), FakeUpstream.OK_MODEL});

        int status = chat(m);

        assertThat(attempts()).extracting(UpstreamAttempt::getState).containsExactly("UNKNOWN", "COMPLETED");
        assertThat(attempts().getFirst().getErrorType()).isEqualTo("BAD_RESPONSE");
        assertThat(status).isEqualTo(200);
        assertMoney(CHARGE);
    }

    /** 真的没话说：一个字都没有，用量是输入 9、输出 0。这不是没答好，不换，只收输入的钱。 */
    @Test
    void anAnswerWithoutAWordCostsTheQuestionOnly() throws Exception {
        String m = model(new String[]{a.baseUrl(), FakeUpstream.NOTHING_TO_SAY_MODEL}, new String[]{b.baseUrl(), FakeUpstream.OK_MODEL});

        assertThat(chat(m)).isEqualTo(200);

        assertThat(b.requests()).isZero();
        assertMoney(new BigDecimal("0.000009"));                              // 9 × 1 / 1e6
    }

    /** 管理员把上游的地址填错了，请求根本发不出去：当成没连上，换下一家。 */
    @ParameterizedTest
    @ValueSource(strings = {"api.example.com/v1", "http://bad host/v1"})
    void aMisconfiguredAddressMovesOn(String address) throws Exception {
        // Newly entered invalid URLs must be rejected. Simulate a legacy record separately.
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            catalog.createProvider("invalid-" + userId, address, null))
            .isInstanceOf(com.tokenhub.common.BizException.class)
            .hasFieldOrPropertyWithValue("code", "BAD_PROVIDER_URL");
        String m = model(new String[]{a.baseUrl(), FakeUpstream.OK_MODEL}, new String[]{b.baseUrl(), FakeUpstream.OK_MODEL});
        assertThat(db.update("""
            update providers p join model_routes r on p.id=r.provider_id
            join models m on r.model_id=m.id set p.base_url=? where m.name=? and r.priority=10
            """, address, m)).isOne();

        int status = chat(m);

        assertThat(attempts()).extracting(UpstreamAttempt::getState).containsExactly("FAILED", "COMPLETED");
        assertThat(attempts().getFirst().getErrorType()).isEqualTo("UNREACHABLE");
        assertThat(status).isEqualTo(200);
        assertMoney(CHARGE);
    }

    @Test
    void timeoutUsesUpTheBudgetSoNobodyElseIsTried() throws Exception {
        String m = model(new String[]{a.baseUrl(), FakeUpstream.HANG_MODEL}, new String[]{b.baseUrl(), FakeUpstream.OK_MODEL});

        assertThat(chat(m)).isEqualTo(504);

        assertThat(b.requests()).isZero();
        UpstreamAttempt only = attempts().getFirst();
        assertThat(only.getState()).isEqualTo("UNKNOWN");                     // 上游收没收钱，不知道
        assertThat(only.getCost()).isNull();
        assertMoney(BigDecimal.ZERO);
    }

    @Test
    void atMostThreeUpstreamsAreTried() throws Exception {
        String[] bad = {a.baseUrl(), FakeUpstream.FAIL_MODEL};
        String m = model(bad, bad, bad, new String[]{b.baseUrl(), FakeUpstream.OK_MODEL});

        assertThat(chat(m)).isEqualTo(502);

        assertThat(attempts()).hasSize(3);
        assertThat(b.requests()).isZero();
    }
}
