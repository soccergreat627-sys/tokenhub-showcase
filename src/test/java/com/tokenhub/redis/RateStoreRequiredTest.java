package com.tokenhub.redis;

import com.tokenhub.service.ApiKeyService;
import com.tokenhub.service.UserService;
import com.tokenhub.service.WalletService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "spring.data.redis.port=1")
@AutoConfigureMockMvc
class RateStoreRequiredTest {
    @Test
    void failsBeforePricingOrReservation(@Autowired MockMvc mvc, @Autowired UserService users,
                                        @Autowired ApiKeyService keys, @Autowired WalletService wallets) throws Exception {
        var user = users.create("strict_" + System.nanoTime(), null);
        String key = keys.create(user.getId(), "t").plaintext();
        mvc.perform(post("/v1/chat/completions").header("Authorization", "Bearer " + key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                         {"model":"missing","messages":[{"role":"user","content":"hi"}],"max_tokens":64}
                         """))
            .andExpect(status().isServiceUnavailable())
            .andExpect(jsonPath("$.error.code").value("rate_store_unavailable"));
        assertThat(wallets.get(user.getId()).getReserved()).isZero();
    }
}
