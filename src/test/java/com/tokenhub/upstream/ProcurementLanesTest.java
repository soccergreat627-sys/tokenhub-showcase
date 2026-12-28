package com.tokenhub.upstream;

import com.tokenhub.mapper.WalletMapper;
import com.tokenhub.service.ApiKeyService;
import com.tokenhub.service.ModelCatalogService;
import com.tokenhub.service.UserService;
import com.tokenhub.service.WalletService;
import com.tokenhub.support.FakeUpstream;
import com.tokenhub.support.Races;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"tokenhub.procurement.per-attempt=0.000064",
        "tokenhub.procurement.daily-per-provider=0.000512"})
@AutoConfigureMockMvc
class ProcurementLanesTest {
    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;
    @Autowired UserService users;
    @Autowired WalletService wallets;
    @Autowired WalletMapper walletMapper;
    @Autowired ApiKeyService keys;
    @Autowired ModelCatalogService catalog;

    private FakeUpstream upstream;
    private long user, provider;
    private String key, model;

    @BeforeEach
    void setUp() throws Exception {
        upstream = new FakeUpstream();
        upstream.speak(8, 0);
        String tag = Long.toString(System.nanoTime());
        user = users.create("lanes_" + tag, null).getId();
        key = keys.create(user, "sdk").plaintext();
        wallets.grant(user, BigDecimal.ONE, "lanes-" + user, "seed");
        provider = catalog.createProvider("lanes-" + tag, upstream.baseUrl(), null).getId();
        catalog.setStreamPolicy(provider, "DISCONNECT", "CONSERVATIVE");
        model = "lanes-" + tag;
        long id = catalog.createModel(model, 128).getId();
        catalog.addRoute(id, provider, FakeUpstream.OK_MODEL, 10, BigDecimal.ZERO, BigDecimal.ONE);
        catalog.addPricing(id, BigDecimal.ONE, BigDecimal.TWO);
    }

    @AfterEach
    void close() {
        upstream.close();
    }

    private boolean call(int limit, boolean stream) throws Exception {
        var result = mvc.perform(post("/v1/chat/completions")
                .header("Authorization", "Bearer " + key).contentType("application/json")
                .content("""
                        {"model":"%s","messages":[{"role":"user","content":"hello"}],"max_tokens":%d,"stream":%s}
                        """.formatted(model, limit, stream)));
        var response = result.andReturn().getResponse();
        if (response.getStatus() == 200) {
            if (stream) assertThat(response.getContentAsString()).contains("[DONE]").doesNotContain("\"error\"");
            else result.andExpect(jsonPath("$.usage.completion_tokens").value(64));
            return true;
        }
        result.andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("provider_budget_closed"));
        return false;
    }

    private List<BigDecimal> committedByLane() {
        return db.queryForList("""
                select committed from procurement_days where provider_id=? order by lane
                """, BigDecimal.class, provider);
    }

    private void assertFullAndSettled(int successful, int rejected, int output) {
        assertThat(upstream.requests()).isEqualTo(successful);
        assertThat(db.queryForList("""
                select lane from procurement_days where provider_id=?
                  and daily_cap=0.000064 and group_cap=0.000512 and committed=daily_cap order by lane
                """, Integer.class, provider)).containsExactly(0, 1, 2, 3, 4, 5, 6, 7);
        assertThat(committedByLane()).hasSize(8);
        assertThat(db.queryForObject("select sum(exposure) from procurement_commitments where provider_id=?",
                BigDecimal.class, provider)).isEqualByComparingTo("0.000512");
        assertThat(db.queryForObject("select count(*) from procurement_commitments where provider_id=?",
                Integer.class, provider)).isEqualTo(successful);
        assertThat(db.queryForObject("select count(*) from upstream_attempts where provider_id=?",
                Integer.class, provider)).isEqualTo(successful);
        assertThat(db.queryForObject("""
                select count(*) from procurement_commitments c join upstream_attempts a using(attempt_id)
                  join requests r on r.request_id=a.request_id
                  join wallet_ledger l on l.user_id=r.user_id and l.idem_key=concat('charge:',r.request_id)
                where c.provider_id=? and a.provider_id=c.provider_id and r.user_id=?
                  and c.exposure*1000000=r.max_output_tokens
                  and a.state='COMPLETED' and r.state='SUCCEEDED' and l.entry_type='CHARGE'
                """, Integer.class, provider, user)).isEqualTo(successful);
        assertThat(db.queryForObject("select count(*) from requests where user_id=? and state='FAILED'",
                Integer.class, user)).isEqualTo(rejected);
        assertThat(db.queryForObject("select count(*) from requests where user_id=?",
                Integer.class, user)).isEqualTo(successful + rejected);
        assertThat(db.queryForObject("select count(*) from wallet_ledger where user_id=? and entry_type='CHARGE'",
                Integer.class, user)).isEqualTo(successful);
        var wallet = walletMapper.selectById(user);
        assertThat(wallet.getReserved()).isZero();
        var paid = BigDecimal.valueOf((9L + 2L * output) * successful, 6);
        assertThat(wallet.getBalance()).isEqualByComparingTo(BigDecimal.ONE.subtract(paid));
    }

    @Test
    void concurrentFirstUseCanBuyExactlyEightFullLanes() throws Exception {
        assertThat(Races.run(20, i -> call(64, false))).isEqualTo(8);
        assertFullAndSettled(8, 12, 64);
    }

    @Test
    void rejectedPurchaseLeavesAllFragmentsAvailableForAnExactFit() throws Exception {
        // Each stream actually returns eight tokens. The procurement commitment uses its requested ceiling.
        for (int i = 0; i < 12; i++) assertThat(call(40, true)).isTrue();
        var before = committedByLane();
        assertThat(before.stream().reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("0.000480");
        assertThat(call(33, true)).isFalse();
        assertThat(committedByLane()).isEqualTo(before);
        assertThat(call(32, true)).isTrue();
        assertThat(call(1, true)).isFalse();
        assertFullAndSettled(13, 2, 8);
    }

    @Test
    void competingSmallPurchasesShareTheSameDailyLimit() throws Exception {
        assertThat(Races.run(20, i -> call(40, true))).isEqualTo(12);
        assertThat(Races.run(8, i -> call(32, true))).isEqualTo(1);
        assertFullAndSettled(13, 15, 8);
    }
}
