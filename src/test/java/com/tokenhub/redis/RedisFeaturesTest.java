package com.tokenhub.redis;

import com.tokenhub.entity.LlmModel;
import com.tokenhub.entity.UpstreamProvider;
import com.tokenhub.entity.User;
import com.tokenhub.mapper.ApiKeyMapper;
import com.tokenhub.mapper.UpstreamProviderMapper;
import com.tokenhub.mapper.UserMapper;
import com.tokenhub.service.ApiKeyService;
import com.tokenhub.service.ModelCatalogService;
import com.tokenhub.service.UserService;
import com.tokenhub.service.WalletService;
import com.tokenhub.support.FakeUpstream;
import com.tokenhub.support.Races;
import com.tokenhub.upstream.UpstreamException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Redis 的三处用法，连真的 Redis（2 号库）。这里把限流调成每分钟 5 次、同时 2 个，方便测；流式的时限和正式环境一样，10 分钟。 */
@SpringBootTest(properties = {"tokenhub.limits.key-per-minute=5", "tokenhub.limits.key-running=2", "tokenhub.stream.max-seconds=600"})
@AutoConfigureMockMvc
class RedisFeaturesTest {

    @Autowired MockMvc mvc;
    @Autowired ModelCatalogService catalog;
    @Autowired UserService userService;
    @Autowired ApiKeyService apiKeyService;
    @Autowired WalletService walletService;
    @Autowired UserMapper userMapper;
    @Autowired ApiKeyMapper apiKeyMapper;
    @Autowired UpstreamProviderMapper providerMapper;
    @Autowired ProviderCooldown cooldown;
    @Autowired RateLimiter limiter;
    @Autowired StringRedisTemplate redis;

    private FakeUpstream a;
    private FakeUpstream b;
    private User user;
    private String key;

    @BeforeEach
    void setUp() throws Exception {
        a = new FakeUpstream();
        b = new FakeUpstream();
        user = userService.create("rd_" + System.nanoTime(), null);
        walletService.grant(user.getId(), BigDecimal.ONE, "seed-" + user.getId(), "seed");
        key = apiKeyService.create(user.getId(), "t").plaintext();
    }

    @AfterEach
    void tearDown() {
        a.close();
        b.close();
    }

    private record Setup(String model, UpstreamProvider first, UpstreamProvider second) {}

    /** 第一家是 A，用指定的坏法；needB 时第二家是正常的 B。 */
    private Setup modelOnA(String behaviour, boolean needB) {
        return modelOn(behaviour, needB ? FakeUpstream.OK_MODEL : null);
    }

    /** 先找 A，再找 B，各用各的表现；onB 是 null 就只有 A 一家。 */
    private Setup modelOn(String onA, String onB) {
        long tag = System.nanoTime();
        LlmModel model = catalog.createModel("rd-" + tag, 1024);
        catalog.addPricing(model.getId(), BigDecimal.ONE, BigDecimal.TWO);
        UpstreamProvider pa = catalog.createProvider("rd-a-" + tag, a.baseUrl(), null);
        catalog.addRoute(model.getId(), pa.getId(), onA, 10);
        UpstreamProvider pb = catalog.createProvider("rd-b-" + tag, b.baseUrl(), null);
        if (onB != null) {
            catalog.addRoute(model.getId(), pb.getId(), onB, 20);
        }
        return new Setup(model.getName(), pa, pb);
    }

    private MockHttpServletRequestBuilder chat(String model) {
        return post("/v1/chat/completions").header("Authorization", "Bearer " + key).contentType(MediaType.APPLICATION_JSON)
                .content("{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":64}");
    }

    // ---------- 冷却 ----------

    @Test
    void afterThreeFailuresInARowNobodyIsSentThere() throws Exception {
        Setup s = modelOnA(FakeUpstream.FAIL_MODEL, true);
        for (int i = 0; i < 4; i++) {
            mvc.perform(chat(s.model())).andExpect(status().isOk());          // 成员每次都成功，感觉不到
        }
        assertThat(a.requests()).isEqualTo(3);                                // 第 4 次直接绕开 A
        assertThat(b.requests()).isEqualTo(4);
        assertThat(cooldown.secondsLeft(s.first().getId())).isBetween(50L, 60L);
    }

    @Test
    void a429RestsForAsLongAsItAsks() throws Exception {
        Setup s = modelOnA(FakeUpstream.BUSY_MODEL, true);
        mvc.perform(chat(s.model())).andExpect(status().isOk());
        mvc.perform(chat(s.model())).andExpect(status().isOk());
        assertThat(a.requests()).isEqualTo(1);                                // 一次 429 就歇
        assertThat(cooldown.secondsLeft(s.first().getId())).isBetween(15L, 20L);
    }

    @Test
    void aBrokenProviderKeyDisablesItUntilAnAdminTurnsItBackOn() throws Exception {
        Setup s = modelOnA(FakeUpstream.BAD_KEY_MODEL, true);
        mvc.perform(chat(s.model())).andExpect(status().isOk());
        assertThat(providerMapper.selectById(s.first().getId()).getStatus()).isEqualTo("DISABLED");
        assertThat(providerMapper.selectById(s.first().getId()).getBaseUrl()).isEqualTo(a.baseUrl());   // 别的列没被清空

        catalog.changeProviderStatus(s.first().getId(), "ACTIVE");
        assertThat(cooldown.secondsLeft(s.first().getId())).isZero();
    }

    private String failures(UpstreamProvider provider) {
        return redis.opsForValue().get("tokenhub:fail:" + provider.getId());
    }

    /** 403 常常只是不让用这一个模型，别的模型还好好的，不能把整家都禁了。当成一次普通的失败。 */
    @Test
    void a403ForOneModelDoesNotSwitchTheProviderOff() throws Exception {
        Setup s = modelOnA(FakeUpstream.FORBIDDEN_MODEL, true);
        mvc.perform(chat(s.model())).andExpect(status().isOk());              // 换到 B 了，成员感觉不到
        assertThat(providerMapper.selectById(s.first().getId()).getStatus()).isEqualTo("ACTIVE");
        assertThat(failures(s.first())).isEqualTo("1");
    }

    /** 几家共用一个总时限。轮到它的时候只剩一小半了，没来得及答完不能怪它；时间几乎都是它的，还不答，就得记它一次。 */
    @Test
    void runningOutOfTimeCountsOnlyAgainstAProviderThatHadTime() throws Exception {
        Setup late = modelOn(FakeUpstream.SLOW_FAIL_MODEL, FakeUpstream.HANG_MODEL);   // A 磨蹭了 2 秒，3 秒里只剩 1 秒给 B
        mvc.perform(chat(late.model())).andExpect(status().isGatewayTimeout());
        assertThat(failures(late.first())).isEqualTo("1");
        assertThat(failures(late.second())).isNull();

        Setup early = modelOn(FakeUpstream.FAIL_MODEL, FakeUpstream.HANG_MODEL);       // A 马上就失败了，3 秒几乎都是 B 的
        mvc.perform(chat(early.model())).andExpect(status().isGatewayTimeout());
        assertThat(failures(early.second())).isEqualTo("1");                           // 不记的话，它永远不歇，排在第三的好人永远轮不到
    }

    /** 只有"没来得及"才不怪后面的。它自己回了 500，照样记一次。 */
    @Test
    void aLaterProviderIsStillBlamedForItsOwnFailures() throws Exception {
        Setup s = modelOn(FakeUpstream.SLOW_FAIL_MODEL, FakeUpstream.FAIL_MODEL);      // 轮到 B 的时候，也只剩 1 秒了
        mvc.perform(chat(s.model())).andExpect(status().isBadGateway());
        assertThat(failures(s.first())).isEqualTo("1");
        assertThat(failures(s.second())).isEqualTo("1");
    }

    @Test
    void theOnlyProviderIsStillTriedWhileCooling() throws Exception {
        Setup s = modelOnA(FakeUpstream.FAIL_MODEL, false);
        for (int i = 0; i < 4; i++) {
            mvc.perform(chat(s.model())).andExpect(status().isBadGateway());
        }
        assertThat(a.requests()).isEqualTo(4);                                // 没别人可找，歇着也试一次
    }

    @Test
    void oneSuccessWipesOutEarlierFailures() {
        UpstreamProvider p = catalog.createProvider("rd-count-" + System.nanoTime(), a.baseUrl(), null);
        UpstreamException e = new UpstreamException(UpstreamException.Kind.UNREACHABLE, "x", null);
        cooldown.failed(p, e);
        cooldown.failed(p, e);
        cooldown.succeeded(p.getId());
        cooldown.failed(p, e);
        cooldown.failed(p, e);
        assertThat(cooldown.coolingAmong(List.of(p.getId()))).isEmpty();      // 2 + 2，但中间成功过，不算连续 4 次
        cooldown.failed(p, e);
        assertThat(cooldown.coolingAmong(List.of(p.getId()))).containsExactly(p.getId());
    }

    // ---------- 限流 ----------

    @Test
    void aHundredThreadsGetExactlyTen() throws Exception {
        String window = "tokenhub:test:" + System.nanoTime();
        int ok = Races.run(100, i -> limiter.window(window, 10, Duration.ofMinutes(1)).allowed());
        assertThat(ok).isEqualTo(10);
    }

    @Test
    void theWindowSlidesInsteadOfResetting() throws Exception {
        String window = "tokenhub:test:" + System.nanoTime();
        Duration second = Duration.ofSeconds(1);
        assertThat(limiter.window(window, 3, second).allowed()).isTrue();   // 0 毫秒：第 1 次
        Thread.sleep(600);
        assertThat(limiter.window(window, 3, second).allowed()).isTrue();   // 600 毫秒：第 2、3 次
        assertThat(limiter.window(window, 3, second).allowed()).isTrue();
        RateLimiter.Decision full = limiter.window(window, 3, second);
        assertThat(full.allowed()).isFalse();
        assertThat(full.waitMillis()).isBetween(1L, 400L);                      // 等第 1 次滑出去就行，不用等满 1 秒
        Thread.sleep(450);                                                      // 1050 毫秒：第 1 次滑出去了，只空出一个位置
        assertThat(limiter.window(window, 3, second).allowed()).isTrue();
        assertThat(limiter.window(window, 3, second).allowed()).isFalse();
    }

    @Test
    void theSixthRequestInAMinuteIs429() throws Exception {
        Setup s = modelOnA(FakeUpstream.OK_MODEL, false);
        for (int left = 4; left >= 0; left--) {
            mvc.perform(chat(s.model())).andExpect(status().isOk())
                    .andExpect(header().string("X-RateLimit-Remaining-Requests", String.valueOf(left)));
        }
        String wait = mvc.perform(chat(s.model())).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.type").value("rate_limit_error"))
                .andReturn().getResponse().getHeader("Retry-After");
        assertThat(Integer.parseInt(wait)).isBetween(50, 60);
        assertThat(a.requests()).isEqualTo(5);                                  // 被拦的那次没有到上游
    }

    @Test
    void onlySoManyMayBeUnfinishedAtOnce() throws Exception {
        String who = "test-" + System.nanoTime();
        Duration minute = Duration.ofMinutes(1);
        int in = Races.run(100, i -> limiter.enter(who, "r" + i, 10, minute, 1000, minute).allowed());
        assertThat(in).isEqualTo(10);                                           // 100 个一起来，只进得去 10 个

        assertThat(limiter.enter(who, "late", 10, minute, 1000, minute).verdict()).isEqualTo(RateLimiter.Verdict.TOO_MANY_RUNNING);
        for (int i = 0; i < 100; i++) {
            limiter.leave(who, "r" + i);                                        // 跑完了，让出来
        }
        assertThat(limiter.enter(who, "late", 10, minute, 1000, minute).allowed()).isTrue();
    }

    @Test
    void slowRequestsStillCountAfterTheirMinuteIsOver() throws Exception {
        String who = "test-" + System.nanoTime();
        Duration window = Duration.ofMillis(200), longRun = Duration.ofMinutes(1);
        assertThat(limiter.enter(who, "slow-1", 2, longRun, 2, window).allowed()).isTrue();
        assertThat(limiter.enter(who, "slow-2", 2, longRun, 2, window).allowed()).isTrue();
        Thread.sleep(250);                                                      // 窗口过去了，按"问得多快"看，像是没人来过
        assertThat(limiter.enter(who, "new", 2, longRun, 2, window).verdict())
                .isEqualTo(RateLimiter.Verdict.TOO_MANY_RUNNING);               // 但那两个还没跑完，照样拦
    }

    @Test
    void aDeadGatewayDoesNotHoldItsPlacesForever() throws Exception {
        String who = "test-" + System.nanoTime();
        Duration minute = Duration.ofMinutes(1);
        limiter.enter(who, "never-left", 1, Duration.ofMillis(300), 100, minute);   // 进来以后网关死了，没人替它让位置
        assertThat(limiter.enter(who, "next", 1, Duration.ofMillis(300), 100, minute).allowed()).isFalse();
        Thread.sleep(350);
        assertThat(limiter.enter(who, "next", 1, Duration.ofMillis(300), 100, minute).allowed()).isTrue();   // 到点自己清掉
    }

    /** 一个流最长说 10 分钟，它的位置就得留 10 分钟以上，不然话还没说完，位置先被当成"网关死了"清掉了。 */
    @Test
    void aPlaceIsKeptLongerThanTheLongestStream() {
        Long keyId = apiKeyService.findByPlaintext(key).getId();
        limiter.enter(keyId, "a-long-stream");
        assertThat(redis.getExpire("tokenhub:running:{" + keyId + "}")).isGreaterThan(600);
        limiter.leave(keyId, "a-long-stream");
    }

    @Test
    void aBusyKeyIsToldSoAndEveryRequestGivesItsPlaceBack() throws Exception {
        Setup good = modelOnA(FakeUpstream.OK_MODEL, false);
        Long keyId = apiKeyService.findByPlaintext(key).getId();
        limiter.enter(keyId, "other-1");
        limiter.enter(keyId, "other-2");
        mvc.perform(chat(good.model())).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.code").value("too_many_running"))
                .andExpect(header().string("Retry-After", "2"));
        limiter.leave(keyId, "other-1");
        limiter.leave(keyId, "other-2");

        mvc.perform(chat(good.model())).andExpect(status().isOk());              // 成功的
        mvc.perform(chat("no-such-model")).andExpect(status().isNotFound());     // 失败的
        assertThat(redis.opsForZSet().zCard("tokenhub:running:{" + keyId + "}")).isZero();   // 都把位置让出来了
    }

    // ---------- key 缓存 ----------

    private int models() throws Exception {
        return mvc.perform(get("/v1/models").header("Authorization", "Bearer " + key)).andReturn().getResponse().getStatus();
    }

    @Test
    void aCheckedKeyIsRememberedAndForgottenWhenTheMemberIsDisabled() throws Exception {
        assertThat(models()).isEqualTo(200);                                    // 第一次查库，查完放进 Redis
        String cacheKey = "tokenhub:key:" + apiKeyService.findByPlaintext(key).getKeyHash();
        assertThat(redis.hasKey(cacheKey)).isTrue();

        User sneaky = new User();                                               // 绕过 service 直接改库，缓存不知道
        sneaky.setId(user.getId());
        sneaky.setStatus("DISABLED");
        userMapper.updateById(sneaky);
        assertThat(models()).isEqualTo(401);                                    // 陈旧缓存不能授权
        Setup s = modelOnA(FakeUpstream.OK_MODEL, false);
        mvc.perform(chat(s.model())).andExpect(status().isUnauthorized());
        assertThat(a.requests()).isZero();

        userService.changeStatus(user.getId(), "DISABLED");                     // 走正路：改库，然后删缓存
        assertThat(redis.hasKey(cacheKey)).isFalse();
        assertThat(models()).isEqualTo(401);                                    // 立刻失效
    }

    @Test
    void cachedHintCannotSelectADifferentKeyOrMember() throws Exception {
        var other = userService.create("hint_" + System.nanoTime(), null);
        var foreign = apiKeyService.create(other.getId(), "foreign").entity();
        walletService.grant(other.getId(), BigDecimal.ONE, "hint-" + other.getId(), null);
        String cacheKey = "tokenhub:key:" + apiKeyService.findByPlaintext(key).getKeyHash();
        redis.opsForValue().set(cacheKey, other.getId() + ":MEMBER:" + foreign.getId(), Duration.ofSeconds(60));
        Setup s = modelOnA(FakeUpstream.OK_MODEL, false);
        mvc.perform(chat(s.model())).andExpect(status().isUnauthorized());
        assertThat(a.requests()).isZero();
        assertThat(apiKeyMapper.selectById(foreign.getId()).getLastUsedAt()).isNull();
        assertThat(walletService.get(other.getId()).getBalance()).isEqualByComparingTo(BigDecimal.ONE);
        redis.opsForValue().set(cacheKey, "malformed", Duration.ofSeconds(60));
        mvc.perform(chat(s.model())).andExpect(status().isOk());               // 格式错误回查数据库
        assertThat(a.requests()).isOne();
    }

    @Test
    void staleCacheAfterRevocationCannotListModelsOrSpend() throws Exception {
        assertThat(models()).isEqualTo(200);
        var existing = apiKeyService.findByPlaintext(key);
        existing.setStatus("DISABLED");
        apiKeyMapper.updateById(existing);
        Setup s = modelOnA(FakeUpstream.OK_MODEL, false);
        assertThat(models()).isEqualTo(401);
        mvc.perform(chat(s.model())).andExpect(status().isUnauthorized());
        assertThat(a.requests()).isZero();
        assertThat(walletService.get(user.getId()).getBalance()).isEqualByComparingTo(BigDecimal.ONE);
    }

    @Test
    void lastUsedIsWrittenAtMostOnceAMinute() throws Exception {
        models();
        var id = apiKeyService.findByPlaintext(key).getId();
        var first = apiKeyMapper.selectById(id).getLastUsedAt();
        assertThat(first).isNotNull();
        models();
        models();
        assertThat(apiKeyMapper.selectById(id).getLastUsedAt()).isEqualTo(first);   // 一分钟内不再写库
    }
}
