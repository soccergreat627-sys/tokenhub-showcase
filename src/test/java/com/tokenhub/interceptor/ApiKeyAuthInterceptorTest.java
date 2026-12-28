package com.tokenhub.interceptor;

import com.tokenhub.entity.User;
import com.tokenhub.service.ApiKeyService;
import com.tokenhub.service.UserService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class ApiKeyAuthInterceptorTest {

    @Autowired com.tokenhub.service.ConsoleSessions sessions;

    private String login(com.tokenhub.entity.User user) {
        String password = com.tokenhub.common.Ulid.next();
        sessions.setPassword(user.getId(),password);
        return sessions.login(user.getUsername(),password).token();
    }

    @Autowired MockMvc mvc;
    @Autowired UserService userService;
    @Autowired ApiKeyService apiKeyService;

    @Test
    void missingKeyIs401() throws Exception {
        mvc.perform(get("/api/admin/users"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void consoleRequiresLoginAndRestrictsMembers() throws Exception {
        User member = userService.create("kim_" + System.nanoTime(), null);
        String key = apiKeyService.create(member.getId(), "k").plaintext();

        mvc.perform(get("/api/admin/users").header("Authorization", "Bearer " + key)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/me/wallet").header("Authorization", "Bearer " + key)).andExpect(status().isUnauthorized());
        mvc.perform(get("/v1/models").header("Authorization", "Bearer " + key)).andExpect(status().isOk());
        key = login(member);
        mvc.perform(get("/v1/models").header("Authorization", "Bearer " + key)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/users").header("Authorization", "Bearer " + key)).andExpect(status().isForbidden());

        mvc.perform(get("/api/me/wallet").header("Authorization", "Bearer " + key))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(member.getId()));
    }

    /** 网址换个写法，到的还是管理接口：%61 就是 a，分号后面的不算。原来拿他写的网址去比，没认出来，成员就能给自己加钱。 */
    @ParameterizedTest
    @ValueSource(strings = {"/api/%61dmin/users", "/%61pi/admin/users", "/api/admin;x=1/users", "/api;x/admin/users"})
    void anotherSpellingOfAnAdminPathIsStillForAdminsOnly(String path) throws Exception {
        String member = login(userService.create("sly_" + System.nanoTime(), null));
        String admin = login(userService.create("lee_" + System.nanoTime(), "ADMIN"));

        mvc.perform(get(URI.create(path)).header("Authorization", "Bearer " + member)).andExpect(status().isForbidden());
        mvc.perform(get(URI.create(path)).header("Authorization", "Bearer " + admin)).andExpect(status().isOk());   // 确实到得了那个接口
    }

    @Test
    void administratorCanOnlyManageKeysForMembers() throws Exception {
        User admin = userService.create("lee_" + System.nanoTime(), "ADMIN");
        User other = userService.create("manager_" + System.nanoTime(), "ADMIN");
        String bearer = "Bearer " + login(admin);
        for (String path : new String[]{"/api/me/keys", "/api/admin/users/" + admin.getId() + "/keys",
                "/api/admin/users/" + other.getId() + "/keys"}) {
            mvc.perform(post(path).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"forbidden\"}"))
                    .andExpect(status().isForbidden());
        }
        assertThat(apiKeyService.listByUser(admin.getId())).isEmpty();
        assertThat(apiKeyService.listByUser(other.getId())).isEmpty();
        mvc.perform(get("/api/me/keys").header("Authorization", bearer)).andExpect(status().isForbidden());
        mvc.perform(get(URI.create("/api/%6de/wallet")).header("Authorization", bearer)).andExpect(status().isForbidden());
        mvc.perform(post("/api/me/chat/completions").header("Authorization", bearer))
                .andExpect(status().isForbidden());
    }

    @Test
    void legacyAdminKeyCannotOpenConsoleOrCallSdkEvenWithCachedMemberRole(
            @Autowired org.springframework.jdbc.core.JdbcTemplate db) throws Exception {
        User user = userService.create("legacy_" + System.nanoTime(), "MEMBER");
        var key = apiKeyService.create(user.getId(), "legacy");
        String bearer = "Bearer " + key.plaintext();
        mvc.perform(get("/v1/models").header("Authorization", bearer)).andExpect(status().isOk());
        db.update("update users set role='ADMIN' where id=?", user.getId());
        assertThat(apiKeyService.activeForUser(user.getId())).isEmpty();
        mvc.perform(get("/api/admin/users").header("Authorization", bearer)).andExpect(status().isUnauthorized());
        mvc.perform(get("/v1/models").header("Authorization", bearer)).andExpect(status().isUnauthorized());
        mvc.perform(post("/v1/chat/completions").header("Authorization", bearer)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"missing","messages":[{"role":"user","content":"hi"}]}
                                """))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void membersCanCreateAndRevokeOnlyTheirOwnKeys() throws Exception {
        var member = userService.create("owner_" + System.nanoTime(), "MEMBER");
        var other = userService.create("separate_" + System.nanoTime(), "MEMBER");
        var foreign = apiKeyService.create(other.getId(), "private");
        String bearer = "Bearer " + login(member);
        String path = "/api/me/keys";
        for (String name : new String[]{"desktop", "ci"}) {
            mvc.perform(post(path).header("Authorization", bearer).param("userId", other.getId().toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"name":"%s","requireIdempotency":true,"expiresAt":"2099-01-01T00:00:00Z"}
                                    """.formatted(name)))
                    .andExpect(status().isCreated()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.key").isString()).andExpect(jsonPath("$.keyHash").doesNotExist())
                    .andExpect(jsonPath("$.requireIdempotency").value(true));
        }
        var mine = apiKeyService.listByUser(member.getId());
        assertThat(mine).hasSize(2);
        assertThat(apiKeyService.listByUser(other.getId())).hasSize(1);
        mvc.perform(delete(path + "/" + foreign.entity().getId()).header("Authorization", bearer))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("KEY_NOT_FOUND"));
        mvc.perform(get("/v1/models").header("Authorization", "Bearer " + foreign.plaintext()))
                .andExpect(status().isOk());
        mvc.perform(delete(path + "/" + mine.getFirst().getId()).header("Authorization", bearer))
                .andExpect(status().isNoContent());
        mvc.perform(get(path).header("Authorization", bearer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].status").value("DISABLED"))
                .andExpect(jsonPath("$[1].status").value("ACTIVE"))
                .andExpect(jsonPath("$[1].name").value("ci"))
                .andExpect(jsonPath("$[1].keyHint").isString())
                .andExpect(jsonPath("$[1].key").doesNotExist())
                .andExpect(jsonPath("$[1].keyHash").doesNotExist());
        mvc.perform(post("/api/me/chat/completions").header("Authorization", bearer)
                        .header("X-Console-Key-Id", mine.getFirst().getId()))
                .andExpect(status().isForbidden());
    }

    @Test
    void redisLossAndLogoutOnlyInvalidateTheAffectedLogin() throws Exception {
        var user=userService.create("session_"+System.nanoTime(),null);
        String password=com.tokenhub.common.Ulid.next();
        sessions.setPassword(user.getId(),password);
        String one=sessions.login(user.getUsername(),password).token();
        String two=sessions.login(user.getUsername(),password).token();
        mvc.perform(get("/api/session").header("Authorization","Bearer "+one))
            .andExpect(status().isOk()).andExpect(jsonPath("$.username").value(user.getUsername()));
        String redisKey="tokenhub:session:"+com.nimbusds.jwt.SignedJWT.parse(one).getJWTClaimsSet().getJWTID();
        org.assertj.core.api.Assertions.assertThat(redis.getExpire(redisKey)).isBetween(3500L,3600L);
        redis.delete(redisKey);
        mvc.perform(get("/api/me/wallet").header("Authorization","Bearer "+one)).andExpect(status().isUnauthorized());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/session")
            .header("Authorization","Bearer "+two)).andExpect(status().isNoContent());
        mvc.perform(get("/api/session").header("Authorization","Bearer "+two)).andExpect(status().isUnauthorized());
    }

    @Autowired org.springframework.data.redis.core.StringRedisTemplate redis;

    @Test
    void administratorIssuesExpiringKeyWithIdempotencyFromFirstCall() throws Exception {
        var admin = userService.create("issuer_" + System.nanoTime(), "ADMIN");
        var member = userService.create("recipient_" + System.nanoTime(), "MEMBER");
        String bearer = "Bearer " + login(admin);
        String path = "/api/admin/users/" + member.getId() + "/keys";
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
                .header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"name":"ci","expiresAt":"2099-07-01T10:00:00+08:00","requireIdempotency":true}
                        """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.key").isString())
                .andExpect(jsonPath("$.keyHash").doesNotExist())
                .andExpect(jsonPath("$.expiresAt").value("2099-07-01T02:00:00Z"))
                .andExpect(jsonPath("$.requireIdempotency").value(true));
        mvc.perform(get(path).header("Authorization", bearer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].key").doesNotExist())
                .andExpect(jsonPath("$[0].keyHash").doesNotExist())
                .andExpect(jsonPath("$[0].keyHint").isString())
                .andExpect(jsonPath("$[0].requireIdempotency").value(true))
                .andExpect(jsonPath("$[0].expiresAt").value("2099-07-01T02:00:00Z"));
    }

    @Test
    void pastExpiryNeverCreatesAKey() throws Exception {
        var admin = userService.create("issuer_" + System.nanoTime(), "ADMIN");
        var member = userService.create("recipient_" + System.nanoTime(), "MEMBER");
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post("/api/admin/users/" + member.getId() + "/keys")
                .header("Authorization", "Bearer " + login(admin)).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"name":"bad","expiresAt":"2001-01-01T00:00:00Z"}
                        """))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_KEY_EXPIRY"));
        assertThat(apiKeyService.listByUser(member.getId())).isEmpty();
    }

    @Test
    void enablingAnAccountDoesNotRestorePreDisableSessions() throws Exception {
        User user = userService.create("off_" + System.nanoTime(), null);
        String password = com.tokenhub.common.Ulid.next();
        sessions.setPassword(user.getId(), password);
        var old = sessions.login(user.getUsername(), password);
        userService.changeStatus(user.getId(), "DISABLED");
        userService.changeStatus(user.getId(), "ACTIVE");
        mvc.perform(get("/api/session").header("Authorization", "Bearer " + old.token()))
                .andExpect(status().isUnauthorized());
        var fresh = sessions.login(user.getUsername(), password);
        mvc.perform(get("/api/session").header("Authorization", "Bearer " + fresh.token()))
                .andExpect(status().isOk());
    }

    @Test
    void startupDoesNotOverrideAnExistingPasswordAndResetRevokesOldLogins() throws Exception {
        User user = userService.create("bootstrap_" + System.nanoTime(), "ADMIN");
        String initial = com.tokenhub.common.Ulid.next();
        sessions.initializeAdminPassword(user.getId(), initial);
        var old = sessions.login(user.getUsername(), initial);
        String other = com.tokenhub.common.Ulid.next();
        sessions.initializeAdminPassword(user.getId(), other);
        mvc.perform(get("/api/session").header("Authorization", "Bearer " + old.token()))
                .andExpect(status().isOk());
        sessions.login(user.getUsername(), initial);
        sessions.setPassword(user.getId(), other);
        mvc.perform(get("/api/session").header("Authorization", "Bearer " + old.token()))
                .andExpect(status().isUnauthorized());
        sessions.login(user.getUsername(), other);
    }

    @Test
    void anAmbiguousAuthorizationHeaderIsRejected() throws Exception {
        User member = userService.create("headers_" + System.nanoTime(), null);
        String key = "Bearer " + apiKeyService.create(member.getId(), "local").plaintext();
        mvc.perform(get("/v1/models").header("Authorization", key, key))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void playgroundCannotSpendAnotherAccountsKey() throws Exception {
        User user=userService.create("caller_"+System.nanoTime(),null);
        User other=userService.create("other_"+System.nanoTime(),null);
        var foreign=apiKeyService.create(other.getId(),"foreign").entity();
        String token=login(user);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/me/chat/completions")
            .header("Authorization","Bearer "+token).header("X-Console-Key-Id",foreign.getId())
            .contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isForbidden());
    }

    /** 唯一的管理员把自己禁用了，就没人能再放他进来，下次启动还会起不来。所以自己的状态自己不能改，别人的可以。 */
    @Test
    void anAdminCannotShutHimselfOut() throws Exception {
        User admin = userService.create("lee_" + System.nanoTime(), "ADMIN");
        User another = userService.create("ann_" + System.nanoTime(), "ADMIN");
        String key = login(admin);
        disable(admin, key).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CANNOT_CHANGE_YOURSELF"));
        disable(another, key).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DISABLED"));
        mvc.perform(get("/api/admin/users").header("Authorization", "Bearer " + key)).andExpect(status().isOk());   // 他自己还进得来
    }

    private ResultActions disable(User who, String adminKey) throws Exception {
        return mvc.perform(patch("/api/admin/users/" + who.getId() + "/status").header("Authorization", "Bearer " + adminKey)
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"DISABLED\"}"));
    }

    @Test
    void disabledUserKeyIs401() throws Exception {
        User member = userService.create("max_" + System.nanoTime(), null);
        String key = apiKeyService.create(member.getId(), "k").plaintext();
        key=login(member);
        userService.changeStatus(member.getId(), "DISABLED");

        mvc.perform(get("/api/me/wallet").header("Authorization", "Bearer " + key))
                .andExpect(status().isUnauthorized());
    }
}
