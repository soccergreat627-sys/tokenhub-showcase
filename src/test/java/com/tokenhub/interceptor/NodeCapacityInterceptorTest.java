package com.tokenhub.interceptor;

import com.tokenhub.common.Ulid;
import com.tokenhub.service.ApiKeyService;
import com.tokenhub.service.ConsoleSessions;
import com.tokenhub.service.UserService;
import com.tokenhub.service.WalletService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"tokenhub.limits.node-running=1", "tokenhub.limits.key-per-minute=1"})
@AutoConfigureMockMvc
class NodeCapacityInterceptorTest {

    @Test
    void overloadBeforeBodyAndQuotaButStopStillWorks(@Autowired MockMvc mvc,
             @Autowired NodeCapacityInterceptor gate, @Autowired UserService users, @Autowired ApiKeyService keys,
             @Autowired ConsoleSessions sessions, @Autowired WalletService wallets) throws Exception {
        var member = users.create("load_" + Ulid.next(), "MEMBER");
        String password = Ulid.next();
        sessions.setPassword(member.getId(), password);
        String console = "Bearer " + sessions.login(member.getUsername(), password).token();
        String key = "Bearer " + keys.create(member.getId(), "sdk").plaintext();
        var held = new MockHttpServletRequest();
        gate.preHandle(held, null, this);
        try {
            for (boolean sdk : new boolean[]{true, false}) {
                mvc.perform(post(sdk ? "/v1/chat/completions" : "/api/me/chat/completions")
                        .header("Authorization", sdk ? key : console)
                        .contentType(MediaType.APPLICATION_JSON).content("bad json"))
                        .andExpect(status().isServiceUnavailable())
                        .andExpect(header().string("Retry-After", "2"))
                        .andExpect(jsonPath("$.error.code").value("gateway_busy"));
            }
            mvc.perform(post("/api/me/requests/" + Ulid.next() + "/stop").header("Authorization", console))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.accepted").value(false));
            mvc.perform(get("/v1/models").header("Authorization", key)).andExpect(status().isOk());
            assertThat(wallets.get(member.getId()).getReserved()).isZero();
        } finally {
            gate.afterCompletion(held, null, this, null);
        }
        // No quota lost to overload. First malformed body consumes the quota and returns its local slot.
        mvc.perform(post("/v1/chat/completions").header("Authorization", key)
                .contentType(MediaType.APPLICATION_JSON).content("bad json")).andExpect(status().isBadRequest());
        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/v1/chat/completions").header("Authorization", key)
                    .contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isTooManyRequests()); // downstream preHandle failure must unwind the gate
        }
    }

    @Test
    void afterCompletionCanOnlyReleaseOnce() {
        var registry = new SimpleMeterRegistry();
        assertThatThrownBy(() -> new NodeCapacityInterceptor(0, registry)).isInstanceOf(IllegalArgumentException.class);
        var gate = new NodeCapacityInterceptor(1, registry);
        var request = new MockHttpServletRequest();
        gate.preHandle(request, null, this);
        var active = registry.get("tokenhub.admission.active").gauge();
        assertThat(active.value()).isEqualTo(1);
        assertThatThrownBy(() -> gate.preHandle(new MockHttpServletRequest(), null, this))
                .isInstanceOf(com.tokenhub.common.RateLimitedException.class);
        assertThat(registry.get("tokenhub.admission.rejected").counter().count()).isEqualTo(1);
        gate.afterCompletion(request, null, this, new IllegalStateException("upstream"));
        gate.afterCompletion(request, null, this, null);
        assertThat(active.value()).isZero();
    }
}
