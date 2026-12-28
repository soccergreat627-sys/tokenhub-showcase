package com.tokenhub.interceptor;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.concurrent.ThreadLocalRandom;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 按 IP 限：排在核验 key 之前，乱编 key 来刷的人会先被它拦下。 */
@SpringBootTest(properties = {"tokenhub.limits.ip-per-minute=3", "tokenhub.limits.login-per-minute=1", "tokenhub.limits.stop-per-minute=3"})
@AutoConfigureMockMvc
class IpLimitTest {

    @Autowired MockMvc mvc;

    private static String randomIp() {
        var r = ThreadLocalRandom.current();
        return "10." + r.nextInt(256) + "." + r.nextInt(256) + "." + r.nextInt(256);
    }

    private static MockHttpServletRequestBuilder from(String ip, String path) {
        return get(path).header("Authorization", "Bearer sk-th-made-up").with(request -> {
            request.setRemoteAddr(ip);
            return request;
        });
    }

    @Autowired com.tokenhub.service.UserService users;
    @Autowired com.tokenhub.service.ConsoleSessions sessions;

    @Test
    void exhaustedIpStillAllowsStopsButNeverBypassesSessionOrStopLimit() throws Exception {
        String ip = randomIp();
        String username = "stopip_" + System.nanoTime();
        String password = com.tokenhub.common.Ulid.next();
        sessions.setPassword(users.create(username,null).getId(),password);
        String token = sessions.login(username,password).token();
        for (int i=0; i<3; i++)
            mvc.perform(from(ip,"/v1/models")).andExpect(status().isUnauthorized());
        mvc.perform(from(ip,"/v1/models")).andExpect(status().isTooManyRequests());
        String path = "/api/me/requests/" + com.tokenhub.common.Ulid.next() + "/stop";
        var stop = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                .with(r -> {r.setRemoteAddr(ip); return r;});
        mvc.perform(stop).andExpect(status().isUnauthorized());
        mvc.perform(stop.header("Authorization","Bearer "+token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.accepted").value(false));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/me/requests/stop-pending")
                .header("Authorization","Bearer "+token).with(r -> {r.setRemoteAddr(ip);return r;})
                .contentType("application/json").content("{\"ref\":\""+java.util.UUID.randomUUID()+"\"}"))
                .andExpect(status().isOk());
        mvc.perform(stop).andExpect(status().isTooManyRequests());
    }

    @Test
    void loginThrottleReturnsWindowRetryTime() throws Exception {
        String ip = randomIp();
        var request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/session")
                .with(r -> { r.setRemoteAddr(ip); return r; })
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("""
                    {"username":"unregistered_%s","password":"dummy"}
                    """.formatted(System.nanoTime()));
        mvc.perform(request).andExpect(status().isUnauthorized());
        mvc.perform(request).andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("SLOW_DOWN"));
    }

    @Test
    void someoneGuessingKeysIsStoppedBeforeTheKeyIsEvenLookedUp() throws Exception {
        String attacker = randomIp();
        for (int i = 0; i < 3; i++) {
            mvc.perform(from(attacker, "/v1/models")).andExpect(status().isUnauthorized());
        }
        mvc.perform(from(attacker, "/v1/models")).andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.error.type").value("rate_limit_error"));
        mvc.perform(from(attacker, "/api/me/wallet")).andExpect(status().isTooManyRequests())   // 换个接口也一样
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));

        mvc.perform(from(randomIp(), "/v1/models")).andExpect(status().isUnauthorized());       // 别人不受影响
    }
}
