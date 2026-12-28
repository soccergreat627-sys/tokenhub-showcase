package com.tokenhub.controller;

import com.tokenhub.billing.ReservationService;
import com.tokenhub.billing.ReserveCommand;
import com.tokenhub.common.BizException;
import com.tokenhub.common.Ulid;
import com.tokenhub.entity.User;
import com.tokenhub.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "tokenhub.demo.local-only=true")
@AutoConfigureMockMvc
@Transactional
class LocalCatalogTest {
    private static final String LOCAL = "http://localhost:19001/v1";
    @Autowired MockMvc mvc;
    @Autowired ModelCatalogService catalog;
    @Autowired InvocationCatalog calls;
    @Autowired UserService users;
    @Autowired ConsoleSessions sessions;
    @Autowired ApiKeyService keys;
    @Autowired JdbcTemplate db;
    @Autowired WalletService wallets;
    @Autowired ReservationService reservations;
    @Autowired UsageHistory usage;
    @Autowired SupplierAccounting accounting;

    private String login(User user) {
        String pass = Ulid.next();
        sessions.setPassword(user.getId(), pass);
        return "Bearer " + sessions.login(user.getUsername(), pass).token();
    }

    @Test
    void fixturesRemainAvailableToTestScriptsWithoutEnteringDailyListsOrAggregates() throws Exception {
        String admin = login(users.create("manager_" + Ulid.next(), "ADMIN"));
        var tester = users.create("stream_tester", "MEMBER");
        var member = users.create("local_" + Ulid.next(), "MEMBER");
        var key = keys.create(member.getId(), "sample").entity().getId();
        var testKey = keys.create(tester.getId(), "fixture").entity().getId();
        var fixture = catalog.createModel("demo-chat", 1024);
        var supplier = catalog.createProvider("sandbox-a", LOCAL, null);
        catalog.addRoute(fixture.getId(), supplier.getId(), "mock-small", 1);
        var price = catalog.addPricing(fixture.getId(), BigDecimal.ONE, BigDecimal.TWO);
        var preview = catalog.createModel("qwen-flash", 1024);
        var local = catalog.createProvider("阿里云百炼 · 本机模拟", LOCAL, null);
        catalog.addRoute(preview.getId(), local.getId(), preview.getName(), 1);
        catalog.addPricing(preview.getId(), BigDecimal.ONE, BigDecimal.TWO);

        mvc.perform(get("/api/session").header("Authorization", admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.localSimulation").value(true));
        mvc.perform(get("/api/me/models").header("Authorization", login(member)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[?(@.id == 'demo-chat')]").doesNotExist())
                .andExpect(jsonPath("$.data[?(@.id == 'qwen-flash' && @.localSimulation == true)]").exists());
        for (var entry : Map.of("models","demo-chat","providers","sandbox-a","users","stream_tester").entrySet()) {
            String path = "/api/admin/" + entry.getKey();
            String field = entry.getKey().equals("users") ? "username" : "name";
            String match = "$[?(@." + field + " == '" + entry.getValue() + "')]";
            mvc.perform(get(path).header("Authorization",admin))
                    .andExpect(status().isOk()).andExpect(jsonPath(match).doesNotExist());
            mvc.perform(get(path).header("Authorization",admin).param("includeFixtures","true"))
                    .andExpect(status().isOk()).andExpect(jsonPath(match).exists());
        }
        assertThatThrownBy(() -> calls.quote("demo-chat", key, member.getId())).isInstanceOf(BizException.class);
        assertThat(calls.quote("demo-chat", testKey, tester.getId()).modelId()).isEqualTo(fixture.getId());
        wallets.grant(tester.getId(), BigDecimal.TWO, Ulid.next(), null);
        var ticket = reservations.reserve(new ReserveCommand(tester.getId(), testKey, null, BigDecimal.ONE,
                fixture.getId(), price.getId(), 20, 32, false));
        assertThat(usage.mine(tester.getId(), Map.of()).items()).isEmpty();
        assertThat(usage.mine(tester.getId(), Map.of("scope","archive")).items().getFirst())
                .containsEntry("testRun",true).containsEntry("rid",ticket.getRequestId());
        assertThat(usage.receipt(tester.getId(), ticket.getRequestId())).containsEntry("testRun",true);
        assertThat(accounting.margins(tester.getId()).get("orders").toString()).isEqualTo("0");
        mvc.perform(get("/api/admin/overview").header("Authorization",admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.recent[?(@.model == 'demo-chat')]").doesNotExist());
    }

    @Test
    void externalEndpointsAndKeysAreRejectedEvenForPreexistingRoutes() {
        String external = "https://supplier.invalid/v1";
        var model = catalog.createModel("local-" + Ulid.next(), 128);
        var provider = catalog.createProvider("fixture-" + Ulid.next(), LOCAL, null);
        catalog.addRoute(model.getId(),provider.getId(),"mock-small",1);
        catalog.addPricing(model.getId(), BigDecimal.ONE, BigDecimal.TWO);
        db.update("update providers set api_key='obsolete' where id=?",provider.getId());
        assertThat(calls.routes(model.getId()).getFirst().provider().getApiKey()).isNull();
        db.update("update providers set base_url=? where id=?",external,provider.getId());
        assertThat(calls.routes(model.getId())).isEmpty();
        assertThat(catalog.listAvailable()).noneMatch(m -> m.id().equals(model.getId()));
        assertThatThrownBy(() -> catalog.createProvider("invalid", external, null)).isInstanceOf(BizException.class);
        assertThatThrownBy(() -> catalog.createProvider("invalid", LOCAL, "invalid")).isInstanceOf(BizException.class);
    }
}
