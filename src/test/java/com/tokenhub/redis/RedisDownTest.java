package com.tokenhub.redis;

import com.tokenhub.entity.LlmModel;
import com.tokenhub.entity.User;
import com.tokenhub.service.ApiKeyService;
import com.tokenhub.service.ModelCatalogService;
import com.tokenhub.service.UserService;
import com.tokenhub.service.WalletService;
import com.tokenhub.support.FakeUpstream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 显式配置 SDK 降级时，Redis 离线也可问答和扣款，控制台仍拒绝登录。 */
@SpringBootTest(properties = {"spring.data.redis.port=1", "tokenhub.limits.require-redis=false"})
@AutoConfigureMockMvc
class RedisDownTest {

    @Autowired MockMvc mvc;
    @Autowired com.tokenhub.service.ConsoleSessions sessions;

    @Test
    void passwordAloneCannotCreateAnUntrackedSession() throws Exception {
        User user=userService.create("closed_"+System.nanoTime(),null);
        String pass=com.tokenhub.common.Ulid.next();
        sessions.setPassword(user.getId(),pass);
        mvc.perform(post("/api/session").contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"username":"%s","password":"%s"}
                """.formatted(user.getUsername(),pass)))
            .andExpect(status().isServiceUnavailable())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code")
                .value("SESSION_STORE_UNAVAILABLE"));
    }
    @Autowired ModelCatalogService catalog;
    @Autowired UserService userService;
    @Autowired ApiKeyService apiKeyService;
    @Autowired WalletService walletService;

    @Test
    void theGatewayKeepsWorkingWithoutRedis() throws Exception {
        try (FakeUpstream bad = new FakeUpstream(); FakeUpstream good = new FakeUpstream()) {
            long tag = System.nanoTime();
            LlmModel model = catalog.createModel("down-" + tag, 1024);
            catalog.addPricing(model.getId(), BigDecimal.ONE, BigDecimal.TWO);
            catalog.addRoute(model.getId(), catalog.createProvider("down-a-" + tag, bad.baseUrl(), null).getId(), FakeUpstream.FAIL_MODEL, 10);
            catalog.addRoute(model.getId(), catalog.createProvider("down-b-" + tag, good.baseUrl(), null).getId(), FakeUpstream.OK_MODEL, 20);
            User user = userService.create("down_" + tag, null);
            walletService.grant(user.getId(), BigDecimal.ONE, "seed-" + tag, "seed");
            String key = apiKeyService.create(user.getId(), "t").plaintext();

            long start = System.nanoTime();
            mvc.perform(post("/v1/chat/completions").header("Authorization", "Bearer " + key).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"model\":\"" + model.getName() + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":64}"))
                    .andExpect(status().isOk());
            long millis = (System.nanoTime() - start) / 1_000_000;

            System.out.println("DEMO| one request with redis down: " + millis + " ms");
            assertThat(millis).isLessThan(2_500);                              // 不能因为 Redis 挂了就卡住
            assertThat(walletService.get(user.getId()).getBalance()).isEqualByComparingTo("0.999863");
        }
    }
}
