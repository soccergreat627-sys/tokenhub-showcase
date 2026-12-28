package com.tokenhub.controller;

import com.tokenhub.common.Ulid;
import com.tokenhub.entity.User;
import com.tokenhub.service.ApiKeyService;
import com.tokenhub.service.ConsoleSessions;
import com.tokenhub.service.ModelCatalogService;
import com.tokenhub.service.UserService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class ModelAvailabilityTest {
    @Autowired MockMvc mvc;
    @Autowired ModelCatalogService catalog;
    @Autowired UserService users;
    @Autowired ApiKeyService keys;
    @Autowired ConsoleSessions sessions;

    private String login(User user) {
        String password = Ulid.next();
        sessions.setPassword(user.getId(), password);
        return "Bearer " + sessions.login(user.getUsername(), password).token();
    }

    private ResultActions change(String session, String path, String status) throws Exception {
        return mvc.perform(patch("/api/admin/models/" + path + "/status").header("Authorization", session)
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"" + status + "\"}"));
    }

    @Test
    void aLiveModelCannotFallBackToASimulationEvenWhenItsFirstRouteIsDisabled() {
        String tag = Ulid.next();
        var model = catalog.createModel("live-" + tag, 128);
        var live = catalog.createProvider("live-" + tag, "https://supplier.invalid/v1", null);
        var local = catalog.createProvider("local-" + tag, "http://localhost:19001/v1", null);
        var first = catalog.addRoute(model.getId(), live.getId(), "qwen-flash", 1);
        catalog.changeRouteStatus(model.getId(), first.getId(), "DISABLED");
        assertThatThrownBy(() -> catalog.addRoute(model.getId(), local.getId(), "mock-small", 2))
                .isInstanceOf(com.tokenhub.common.BizException.class);
    }

    @Test
    void publicCatalogRequiresPriceAndAnActiveProviderAndRoute() throws Exception {
        String tag = Ulid.next();
        User member = users.create("catalog_" + tag, "MEMBER");
        String sdk = "Bearer " + keys.create(member.getId(), "sdk").plaintext();
        String session = login(member);
        var model = catalog.createModel("catalog-" + tag, 512);
        String match = "$.data[?(@.id == '" + model.getName() + "')]";
        catalog.addPricing(model.getId(), BigDecimal.ONE, BigDecimal.TWO);
        mvc.perform(get("/v1/models").header("Authorization", sdk))
                .andExpect(status().isOk()).andExpect(jsonPath(match).doesNotExist());

        var provider = catalog.createProvider("sync-" + tag, "http://localhost:9001/v1", null);
        catalog.setStreamPolicy(provider.getId(), "UNSUPPORTED", "CONSERVATIVE");
        catalog.addRoute(model.getId(), provider.getId(), "sync", 1);
        mvc.perform(get("/api/me/models").header("Authorization", session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[?(@.id == '" + model.getName()
                        + "' && @.supportsStreaming == false && @.maxOutputTokens == 512)]").exists());

        var fallback = catalog.createProvider("stream-" + tag, "http://localhost:9001/v1", null);
        catalog.addRoute(model.getId(), fallback.getId(), "stream", 2);
        mvc.perform(get("/v1/models").header("Authorization", sdk))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[?(@.id == '" + model.getName()
                        + "' && @.supportsStreaming == true)]").exists());
        assertThat(catalog.listSellable()).filteredOn(m -> m.getId().equals(model.getId())).hasSize(1);
        catalog.changeProviderStatus(provider.getId(), "DISABLED");
        catalog.changeProviderStatus(fallback.getId(), "DISABLED");
        mvc.perform(get("/v1/models").header("Authorization", sdk))
                .andExpect(status().isOk()).andExpect(jsonPath(match).doesNotExist());
        catalog.changeProviderStatus(fallback.getId(), "ACTIVE");
        mvc.perform(get("/api/me/models").header("Authorization", session))
                .andExpect(status().isOk()).andExpect(jsonPath(match).exists());
    }

    @Test
    void adminSwitchesAreScopedAndPreserveExistingPricesAndRoutes() throws Exception {
        String tag = Ulid.next();
        String admin = login(users.create("admin_" + tag, "ADMIN"));
        String member = login(users.create("member_" + tag, "MEMBER"));
        var model = catalog.createModel("main-" + tag, 128);
        var other = catalog.createModel("other-" + tag, 128);
        var provider = catalog.createProvider("provider-" + tag, "http://localhost:9001/v1", null);
        var route = catalog.addRoute(model.getId(), provider.getId(), "one", 1);
        String routePath = model.getId() + "/routes/" + route.getId();
        String modelPath = model.getId().toString();
        change(member, modelPath, "DISABLED").andExpect(status().isForbidden());
        change(admin, modelPath, "INVALID").andExpect(status().isBadRequest());
        change(admin, other.getId() + "/routes/" + route.getId(), "DISABLED")
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("ROUTE_NOT_FOUND"));
        change(admin, modelPath, "ACTIVE").andExpect(status().isOk())
                .andExpect(jsonPath("$.availableRouteCount").value(1))
                .andExpect(jsonPath("$.available").value(false));
        var price = catalog.addPricing(model.getId(), BigDecimal.ZERO, BigDecimal.ZERO);
        change(admin, routePath, "DISABLED").andExpect(status().isOk())
                .andExpect(jsonPath("$.availableRouteCount").value(0))
                .andExpect(jsonPath("$.available").value(false));
        assertThat(catalog.listAvailable()).noneMatch(m -> m.id().equals(model.getId()));
        change(admin, routePath, "ACTIVE").andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.routes[0].providerStatus").value("ACTIVE"))
                .andExpect(jsonPath("$.supportsStreaming").value(true));
        change(admin, modelPath, "DISABLED").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DISABLED"))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.routes[0].available").value(true));
        assertThat(catalog.listAvailable()).noneMatch(m -> m.id().equals(model.getId()));
        catalog.changeProviderStatus(provider.getId(), "DISABLED");
        change(admin, modelPath, "ACTIVE").andExpect(status().isOk())
                .andExpect(jsonPath("$.routes[0].providerStatus").value("DISABLED"))
                .andExpect(jsonPath("$.routes[0].available").value(false))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.pricing.id").value(price.getId()));
    }
}
