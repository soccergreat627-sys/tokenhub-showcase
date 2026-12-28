package com.tokenhub.upstream;

import com.tokenhub.billing.CostCalculator;
import com.tokenhub.mapper.WalletMapper;
import com.tokenhub.service.*;
import com.tokenhub.support.FakeUpstream;
import com.tokenhub.support.Races;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest(properties={"tokenhub.procurement.per-attempt=0.000064","tokenhub.procurement.daily-per-provider=0.000192"})
@AutoConfigureMockMvc
class ProcurementLimitsTest {
    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;
    @Autowired UserService users;
    @Autowired WalletService wallets;
    @Autowired WalletMapper walletMapper;
    @Autowired ApiKeyService keys;
    @Autowired ModelCatalogService catalog;
    private FakeUpstream fake;
    private long user, provider;
    private String key;

    @BeforeEach
    void setUp() throws Exception {
        fake = new FakeUpstream();
        String tag = Long.toString(System.nanoTime());
        user = users.create("cost_" + tag, null).getId();
        key = keys.create(user,"key").plaintext();
        wallets.grant(user, BigDecimal.ONE,"seed-"+user,"seed");
        provider = catalog.createProvider("budget-"+tag, fake.baseUrl(), null).getId();
    }

    @AfterEach void close() { fake.close(); }

    String model(boolean priced) {
        String name = "budget-" + System.nanoTime();
        long id = catalog.createModel(name, 128).getId();
        catalog.addRoute(id,provider,FakeUpstream.OK_MODEL,10,
                priced ? BigDecimal.ZERO : null, priced ? BigDecimal.ONE : null);
        catalog.addPricing(id, BigDecimal.ONE, BigDecimal.valueOf(2));
        return name;
    }

    boolean call(String model, int limit, boolean stream, String failure) throws Exception {
        var res = mvc.perform(post("/v1/chat/completions").header("Authorization", "Bearer "+key)
                .contentType("application/json").content("""
                    {"model":"%s","messages":[{"role":"user","content":"hello"}],"max_tokens":%d,"stream":%s}
                    """.formatted(model,limit,stream))).andReturn().getResponse();
        if (res.getStatus()==200) return true;
        assertThat(res.getStatus()).isEqualTo(503);
        assertThat(res.getContentAsString()).contains(failure);
        return false;
    }

    @Test void tenCallsCanOnlyPurchaseThreeAttempts() throws Exception {
        String model = model(true);
        int success = Races.run(10, i -> call(model,64,false,"provider_budget_closed"));
        assertThat(success).isEqualTo(3);
        assertThat(fake.requests()).isEqualTo(3);
        assertThat(db.queryForObject("select committed from procurement_days where provider_id=?",BigDecimal.class,provider))
                .isEqualByComparingTo("0.000192");
        assertThat(db.queryForObject("""
                select count(*) from procurement_commitments c join upstream_attempts a using(attempt_id)
                where c.provider_id=? and a.provider_id=c.provider_id
                """,Integer.class,provider)).isEqualTo(3);
        assertThat(walletMapper.selectById(user).getReserved()).isEqualByComparingTo("0");
        assertThat(walletMapper.selectById(user).getBalance()).isEqualByComparingTo("0.999589");
    }

    @Test void unpricedOversizedOrUnverifiedNeverReachesSupplier() throws Exception {
        String priced = model(true);
        assertThat(call(model(false),64,false,"missing_supplier_quote")).isFalse();
        assertThat(call(priced,65,false,"attempt_budget_exceeded")).isFalse();
        assertThat(call(priced,64,true,"unverified_cancellation")).isFalse();
        assertThat(fake.requests()).isZero();
        assertThat(walletMapper.selectById(user).getBalance()).isEqualByComparingTo("1");
        assertThat(walletMapper.selectById(user).getReserved()).isEqualByComparingTo("0");
        assertThat(db.queryForObject("select count(*) from procurement_commitments where provider_id=?",
                Integer.class,provider)).isZero();
    }

    @Test void skipOversizedQuoteAndOnlyCommitTheActualAttempt() throws Exception {
        String name = "backup-" + System.nanoTime();
        long mid = catalog.createModel(name, 128).getId();
        long backup = catalog.createProvider("bk-" + System.nanoTime(), fake.baseUrl(), null).getId();
        catalog.addRoute(mid, provider, FakeUpstream.FAIL_MODEL, 1, BigDecimal.ZERO, BigDecimal.TEN);
        catalog.addRoute(mid, backup, FakeUpstream.OK_MODEL, 2, BigDecimal.ZERO, BigDecimal.ONE);
        catalog.addPricing(mid, BigDecimal.ONE, BigDecimal.valueOf(2));
        assertThat(call(name,64,false,"unavailable")).isTrue();
        assertThat(fake.requests()).isOne();
        assertThat(db.queryForList("select provider_id from procurement_commitments where provider_id in (?,?)",
                Long.class, provider,backup)).containsExactly(backup);
        assertThat(db.queryForList("select attempt_no from upstream_attempts where provider_id in (?,?)",
                Integer.class,provider,backup)).containsExactly(1);
    }

    @Test void catalogNeverAdvertisesUnquotedOrUnverifiedStreams() {
        String name = model(true);
        String absent = model(false);
        assertThat(catalog.listAvailable()).noneMatch(m->m.name().equals(absent));
        assertThat(catalog.listAvailable()).anyMatch(m->m.name().equals(name) && !m.supportsStreaming());
        catalog.setStreamPolicy(provider, "DISCONNECT", "CONSERVATIVE");
        assertThat(catalog.listAvailable()).anyMatch(m->m.name().equals(name) && m.supportsStreaming());
    }

    @Test void refuseBadConfiguration() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("production");
        for (String[] pair : new String[][] {{"0","0"},{"1","2"},{"1","0.0000000000001"},{"-1","-2"}}) {
            assertThatThrownBy(() -> new ProcurementLimits(db,new CostCalculator(),new SimpleMeterRegistry(),environment,
                    new BigDecimal(pair[0]),new BigDecimal(pair[1]))).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
