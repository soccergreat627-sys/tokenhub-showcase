package com.tokenhub.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tokenhub.entity.LedgerEntry;
import com.tokenhub.entity.LlmModel;
import com.tokenhub.entity.RequestTicket;
import com.tokenhub.entity.UpstreamProvider;
import com.tokenhub.entity.User;
import com.tokenhub.entity.Wallet;
import com.tokenhub.mapper.LedgerMapper;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.mapper.WalletMapper;
import com.tokenhub.service.ApiKeyService;
import com.tokenhub.service.ConsoleSessions;
import com.tokenhub.service.ModelCatalogService;
import com.tokenhub.service.ReconciliationService;
import com.tokenhub.service.UserService;
import com.tokenhub.service.WalletService;
import com.tokenhub.support.FakeUpstream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 整条链：MockMvc 打网关的 /v1，网关真的用 HttpClient 调进程内的假上游，钱真的进测试库。
 * 不加 @Transactional：reserve 和 settle 各自提交，才能验证"失败时预留被放掉"。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ChatCompletionsTest {

    /** 价 1 / 2 每百万，假上游报 9 / 64 个 token：实收 = (9×1 + 64×2) / 1e6 */
    private static final String EXPECTED_CHARGE = "0.000137";

    @Autowired MockMvc mvc;
    @Autowired ModelCatalogService catalog;
    @Autowired UserService userService;
    @Autowired ApiKeyService apiKeyService;
    @Autowired WalletService walletService;
    @Autowired WalletMapper walletMapper;
    @Autowired RequestTicketMapper requestTicketMapper;
    @Autowired LedgerMapper ledgerMapper;
    @Autowired ReconciliationService reconciliation;

    private FakeUpstream upstream;
    private String okModel;
    private String failModel;
    private String hangModel;

    @BeforeAll
    void startUpstreamAndConfigureCatalog() throws Exception {
        upstream = new FakeUpstream();
        long tag = System.nanoTime();
        UpstreamProvider provider = catalog.createProvider("fake-" + tag, upstream.baseUrl(), null);
        okModel = "ok-" + tag;
        failModel = "fail-" + tag;
        hangModel = "hang-" + tag;
        for (var entry : Map.of(okModel, FakeUpstream.OK_MODEL, failModel, FakeUpstream.FAIL_MODEL, hangModel, FakeUpstream.HANG_MODEL).entrySet()) {
            LlmModel model = catalog.createModel(entry.getKey(), 1024);
            catalog.addRoute(model.getId(), provider.getId(), entry.getValue(), 100);
            catalog.addPricing(model.getId(), new BigDecimal("1.000000"), new BigDecimal("2.000000"));
        }
    }

    @AfterAll
    void stopUpstream() {
        upstream.close();
    }

    record Member(Long userId, String key) {}

    private Member memberWithBalance(String balance) {
        User user = userService.create("chat_" + System.nanoTime(), null);
        walletService.grant(user.getId(), new BigDecimal(balance), "seed-" + user.getId(), "seed");
        return new Member(user.getId(), apiKeyService.create(user.getId(), "t").plaintext());
    }

    private static String chatBody(String model) {
        return "{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}],\"max_tokens\":64}";
    }

    private MockHttpServletRequestBuilder chat(String key, String body) {
        return post("/v1/chat/completions").header("Authorization", "Bearer " + key)
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    @Test
    void successfulCallChargesExactlyTheReportedUsage() throws Exception {
        Member m = memberWithBalance("0.01");
        int before = upstream.requests();

        MvcResult result = mvc.perform(chat(m.key(), chatBody(okModel)))
                .andExpect(status().isOk())
                .andExpect(header().exists("X-Request-Id"))
                .andExpect(jsonPath("$.usage.prompt_tokens").value(FakeUpstream.PROMPT_TOKENS))
                .andExpect(jsonPath("$.choices[0].message.content").value("hi"))
                .andReturn();
        String rid = result.getResponse().getHeader("X-Request-Id");

        assertThat(upstream.requests()).isEqualTo(before + 1);
        Wallet w = walletMapper.selectById(m.userId());
        assertThat(w.getBalance()).isEqualByComparingTo(new BigDecimal("0.01").subtract(new BigDecimal(EXPECTED_CHARGE)));
        assertThat(w.getReserved()).isEqualByComparingTo("0");
        RequestTicket ticket = ticket(rid);
        assertThat(ticket.getState()).isEqualTo("SUCCEEDED");
        assertThat(ticket.getPricingId()).isNotNull();                           // R8: 记下了价格版本
        assertThat(ticket.getMaxOutputTokens()).isEqualTo(64);
        LedgerEntry charge = ledgerMapper.selectOne(new LambdaQueryWrapper<LedgerEntry>().eq(LedgerEntry::getIdemKey, "charge:" + rid));
        assertThat(charge.getAmount()).isEqualByComparingTo("-" + EXPECTED_CHARGE);
    }

    /** 不管他的 Accept 写了什么，回的都是 JSON。原来写 text/event-stream，会先扣钱、再回 500。 */
    @Test
    void theAcceptHeaderCannotTurnAPaidAnswerIntoAnError() throws Exception {
        Member m = memberWithBalance("0.01");
        mvc.perform(chat(m.key(), chatBody(okModel)).accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.usage.prompt_tokens").value(FakeUpstream.PROMPT_TOKENS));
    }

    /** 新版 SDK 把上限叫 max_completion_tokens：照样按它占钱，转发的时候只写 max_tokens。 */
    @Test
    void theNewerNameOfTheLimitWorksToo() throws Exception {
        Member m = memberWithBalance("0.01");
        mvc.perform(chat(m.key(), chatBody(okModel).replace("max_tokens", "max_completion_tokens"))).andExpect(status().isOk());

        assertThat(ticketsOf(m.userId())).singleElement().satisfies(t -> assertThat(t.getMaxOutputTokens()).isEqualTo(64));
        assertThat(upstream.lastRequest()).contains("\"max_tokens\":64").doesNotContain("max_completion_tokens");
    }

    /** 上限写成负数，占的钱就少了；写成别的，也看不懂。一律 400，一分钱不动。 */
    @ParameterizedTest
    @ValueSource(strings = {"0", "-1000", "1.5", "99999999999", "\"many\""})
    void aLimitThatIsNotAPositiveIntegerIs400(String limit) throws Exception {
        Member m = memberWithBalance("0.01");
        for (String name : List.of("max_tokens", "max_completion_tokens")) {
            mvc.perform(chat(m.key(), chatBody(okModel).replace("\"max_tokens\":64", "\"" + name + "\":" + limit)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.type").value("invalid_request_error"));
        }
        assertThat(ticketsOf(m.userId())).isEmpty();
    }

    /** 字只能放在 content 里。放在 tool_calls 里，上游照样收钱（真的 DeepSeek 试过），我们估输入的时候却数不到，说到一半走掉就等于白问。 */
    @ParameterizedTest
    @ValueSource(strings = {"\"content\":\"\",\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"f\",\"arguments\":\"a long document\"}}]",
            "\"content\":\"\",\"function_call\":{\"name\":\"f\",\"arguments\":\"a long document\"}",
            "\"content\":\"\",\"tool_calls\":\"a long document\"",
            "\"content\":null", "\"content\":[{\"type\":\"text\",\"text\":\"hello\"}]"})
    void wordsAnywhereButInContentAre400(String message) throws Exception {
        Member m = memberWithBalance("0.01");
        int before = upstream.requests();

        mvc.perform(chat(m.key(), "{\"model\":\"" + okModel + "\",\"messages\":[{\"role\":\"assistant\"," + message + "},{\"role\":\"user\",\"content\":\"hi\"}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"));

        assertThat(upstream.requests()).isEqualTo(before);
        assertThat(ticketsOf(m.userId())).isEmpty();
    }

    /** SDK 里把上一轮的回答原样放回去，会带着写了 null 的字段，有的上游还写一个空的 []：都不算用了工具。 */
    @ParameterizedTest
    @ValueSource(strings = {"null", "[]"})
    void anEarlierAnswerPutBackAsItCameIsFine(String toolCalls) throws Exception {
        Member m = memberWithBalance("0.01");
        mvc.perform(chat(m.key(), "{\"model\":\"" + okModel + "\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"},"
                        + "{\"role\":\"assistant\",\"content\":\"hi\",\"refusal\":null,\"tool_calls\":" + toolCalls + ",\"function_call\":null},{\"role\":\"user\",\"content\":\"again\"}]}"))
                .andExpect(status().isOk());
    }

    /** 一次只能要一个回答，占的钱就是按一个算的。写成 "100 " 这样的文字，我们读不出数，有的上游却当成 100：说 100 遍，成员只付一遍的钱。 */
    @ParameterizedTest
    @ValueSource(strings = {"2", "\"2\"", "\"100 \"", "\"2.0\"", "1.9", "true", "[2]", "{}"})
    void askingForMoreThanOneAnswerIs400(String n) throws Exception {
        Member m = memberWithBalance("0.01");
        mvc.perform(chat(m.key(), chatBody(okModel).replace("\"max_tokens\":64", "\"max_tokens\":64,\"n\":" + n)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value("n must be 1"));
        assertThat(ticketsOf(m.userId())).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "\"1\"", "null"})
    void askingForOneAnswerIsFine(String n) throws Exception {
        Member m = memberWithBalance("0.01");
        mvc.perform(chat(m.key(), chatBody(okModel).replace("\"max_tokens\":64", "\"max_tokens\":64,\"n\":" + n))).andExpect(status().isOk());
    }

    /**
     * 名字只能小写。有的上游不分大小写，后写的算数：我们看见 max_tokens 是 64，它却照着 MAX_TOKENS 说十万个。
     * 最后那个的 k 不是英文字母 k，是温度单位"开尔文"，长得一样，Go 写的程序也当它是 k。
     */
    @ParameterizedTest
    @ValueSource(strings = {"\"MAX_TOKENS\":100000", "\"Model\":\"another\"", "\"N\":5", "\"Tools\":[]", "\"max_to\u212Aens\":100000"})
    void aNameInAnotherCaseIs400(String extra) throws Exception {
        Member m = memberWithBalance("0.01");
        int before = upstream.requests();
        mvc.perform(chat(m.key(), chatBody(okModel).replace("\"max_tokens\":64", "\"max_tokens\":64," + extra)))
                .andExpect(status().isBadRequest());
        mvc.perform(chat(m.key(), chatBody(okModel).replace("\"content\":\"hello\"", "\"content\":\"hello\"," + extra)))   // 写在消息里面，也一样
                .andExpect(status().isBadRequest());
        assertThat(upstream.requests()).isEqualTo(before);
        assertThat(ticketsOf(m.userId())).isEmpty();
    }

    /** 认得的字段，怎么来的就怎么转给上游。 */
    @Test
    void theUsualFieldsAreForwardedAsTheyAre() throws Exception {
        Member m = memberWithBalance("0.01");
        String usual = "\"temperature\":0.5,\"top_p\":0.9,\"stop\":[\"END\"],\"presence_penalty\":0.1,\"frequency_penalty\":0.2,"
                + "\"seed\":7,\"logit_bias\":{\"50256\":-100},\"logprobs\":true,\"top_logprobs\":2,\"user\":\"u1\"";
        mvc.perform(chat(m.key(), chatBody(okModel).replace("\"max_tokens\":64", "\"max_tokens\":64," + usual))).andExpect(status().isOk());
        assertThat(upstream.lastRequest()).contains(usual);
    }

    /**
     * 不认得的字段一律 400，并且说是哪一个。它可能让上游多收钱，我们却看不出来，差的就得平台出：
     * OpenAI 的 service_tier 写成 priority，单价就更贵；LiteLLM 的 extra_body，里面的 max_tokens 会盖掉外面的。
     */
    @ParameterizedTest
    @ValueSource(strings = {"\"service_tier\":\"priority\"", "\"extra_body\":{\"max_tokens\":100000,\"n\":10}",
            "\"tools\":[]", "\"functions\":null", "\"response_format\":{\"type\":\"json_object\"}", "\"temprature\":0.5"})
    void aFieldWeDoNotKnowIs400(String extra) throws Exception {
        Member m = memberWithBalance("0.01");
        int before = upstream.requests();
        mvc.perform(chat(m.key(), chatBody(okModel).replace("\"max_tokens\":64", "\"max_tokens\":64," + extra)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"))
                .andExpect(jsonPath("$.error.message").value(extra.split("\"")[1] + " is not supported in strict mode"));
        assertThat(upstream.requests()).isEqualTo(before);
        assertThat(ticketsOf(m.userId())).isEmpty();
    }

    /** 模型名写成别的东西，是他写错了：回 400，不能回 500。 */
    @ParameterizedTest
    @ValueSource(strings = {"{\"a\":1}", "[]", "[\"x\"]", "null", "\"  \""})
    void aModelThatIsNotANameIs400(String model) throws Exception {
        Member m = memberWithBalance("0.01");
        mvc.perform(chat(m.key(), "{\"model\":" + model + ",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value("model is required"));
    }

    /** 用错了方法、忘了说自己发的是 JSON，都是调用的人写错了。回 500 的话，SDK 会白白重试。 */
    @Test
    void callingItTheWrongWayIsNotAServerError() throws Exception {
        Member m = memberWithBalance("0.01");
        mvc.perform(get("/v1/chat/completions").header("Authorization", "Bearer " + m.key()))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("Allow", "POST"));
        mvc.perform(chat(m.key(), chatBody(okModel)).contentType(MediaType.APPLICATION_FORM_URLENCODED))   // curl -d 忘了写 -H，就是这样
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"));
        assertThat(ticketsOf(m.userId())).isEmpty();
    }

    @Test
    void insufficientCreditIs402AndTheUpstreamIsNeverCalled() throws Exception {
        Member m = memberWithBalance("0.0001");                                   // 预留要 ≥ 0.000128，不够
        int before = upstream.requests();

        mvc.perform(chat(m.key(), chatBody(okModel)))
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.error.type").value("insufficient_credit"));

        assertThat(upstream.requests()).isEqualTo(before);
        assertThat(ticketsOf(m.userId())).isEmpty();                              // 插的单随事务回滚
        assertThat(walletMapper.selectById(m.userId()).getReserved()).isEqualByComparingTo("0");
    }

    @Test
    void upstreamFailureReleasesTheHoldAndIs502() throws Exception {
        Member m = memberWithBalance("0.01");

        MvcResult result = mvc.perform(chat(m.key(), chatBody(failModel)))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error.type").value("upstream_error"))
                .andExpect(jsonPath("$.error.request_id").isNotEmpty())
                .andReturn();
        String rid = result.getResponse().getHeader("X-Request-Id");

        Wallet w = walletMapper.selectById(m.userId());
        assertThat(w.getBalance()).isEqualByComparingTo("0.01");                 // 没收钱
        assertThat(w.getReserved()).isEqualByComparingTo("0");                   // 预留放掉了
        assertThat(ticket(rid).getState()).isEqualTo("FAILED");
        assertThat(ticket(rid).getStateReason()).isEqualTo("UPSTREAM_BAD_STATUS");
        assertThat(ledgerMapper.selectCount(new LambdaQueryWrapper<LedgerEntry>().eq(LedgerEntry::getIdemKey, "charge:" + rid))).isZero();
    }

    /** 上游发完响应头就装死：HttpClient 自己的超时管不到这里，靠看门狗在截止时间（测试里 3 秒）掐断。 */
    @Test
    void upstreamThatStallsAfterHeadersIs504WithinTheDeadline() throws Exception {
        Member m = memberWithBalance("0.01");
        long start = System.nanoTime();

        MvcResult result = mvc.perform(chat(m.key(), chatBody(hangModel)))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.error.type").value("upstream_timeout"))
                .andReturn();

        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertThat(elapsedMs).isBetween(2_000L, 15_000L);                     // 3 秒掐断的，不是等到假上游 30 秒醒来
        String rid = result.getResponse().getHeader("X-Request-Id");
        Wallet w = walletMapper.selectById(m.userId());
        assertThat(w.getBalance()).isEqualByComparingTo("0.01");
        assertThat(w.getReserved()).isEqualByComparingTo("0");
        assertThat(ticket(rid).getState()).isEqualTo("FAILED");
        assertThat(ticket(rid).getStateReason()).isEqualTo("UPSTREAM_TIMEOUT");
    }

    @Test
    void repeatedControlHeadersNeverReachBilling() throws Exception {
        Member m=memberWithBalance("0.01");
        for(String h:java.util.List.of("Idempotency-Key","X-Stream-Ref"))
            mvc.perform(chat(m.key(),chatBody(okModel)).header(h,"one","two"))
                    .andExpect(status().isBadRequest());
        assertThat(ticketsOf(m.userId())).isEmpty();
    }

    @Test
    void consoleAlwaysRequiresIdempotencyAndRetryReturnsTheOriginalReceipt(
            @Autowired ConsoleSessions sessions) throws Exception {
        User member = userService.create("console_" + System.nanoTime(), "MEMBER");
        walletService.grant(member.getId(), new BigDecimal("0.01"), "seed-" + member.getId(), "seed");
        var key = apiKeyService.create(member.getId(), "optional-for-sdk");
        String password = com.tokenhub.common.Ulid.next();
        sessions.setPassword(member.getId(), password);
        String bearer = "Bearer " + sessions.login(member.getUsername(), password).token();
        String path = "/api/me/chat/completions";
        String body = chatBody(okModel);
        int before = upstream.requests();
        for (String request : List.of(body, body.replace("\"max_tokens\"", "\"stream\":true,\"max_tokens\""))) {
            mvc.perform(post(path).header("Authorization", bearer).header("X-Console-Key-Id", key.entity().getId())
                            .contentType(MediaType.APPLICATION_JSON).content(request))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.message").value("console requests require Idempotency-Key"));
        }
        mvc.perform(post(URI.create("/api/%6de/chat/completions")).header("Authorization", bearer)
                        .header("Idempotency-Key", "   ").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        assertThat(ticketsOf(member.getId())).isEmpty();
        assertThat(upstream.requests()).isEqualTo(before);

        String idem = java.util.UUID.randomUUID().toString();
        var call = post(path).header("Authorization", bearer).header("X-Console-Key-Id", key.entity().getId())
                .header("Idempotency-Key", idem).contentType(MediaType.APPLICATION_JSON).content(body);
        String original = mvc.perform(call).andExpect(status().isOk())
                .andExpect(header().exists("X-Request-Id")).andReturn().getResponse().getHeader("X-Request-Id");
        mvc.perform(call).andExpect(status().isConflict())
                .andExpect(header().string("X-Request-Id", original))
                .andExpect(jsonPath("$.error.request_id").value(original));
        assertThat(upstream.requests()).isEqualTo(before + 1);
        assertThat(ticketsOf(member.getId())).singleElement()
                .satisfies(t -> assertThat(t.getIdempotencyKey()).isEqualTo(idem));
        assertThat(walletMapper.selectById(member.getId()).getBalance())
                .isEqualByComparingTo(new BigDecimal("0.01").subtract(new BigDecimal(EXPECTED_CHARGE)));
    }

    @Test
    void sdkStillHonoursTheIndividualKeyPolicy() throws Exception {
        Member m = memberWithBalance("0.01");
        String required = apiKeyService.create(m.userId(), "strict", null, true).plaintext();
        mvc.perform(chat(required, chatBody(okModel))).andExpect(status().isBadRequest());
        mvc.perform(chat(required, chatBody(okModel)).header("Idempotency-Key", "strict-1"))
                .andExpect(status().isOk());
        mvc.perform(chat(m.key(), chatBody(okModel))).andExpect(status().isOk());
        assertThat(ticketsOf(m.userId())).hasSize(2);
    }

    @Test
    void sameIdempotencyKeyIsChargedOnce() throws Exception {
        Member m = memberWithBalance("0.01");
        String idem = "idem-" + System.nanoTime();

        mvc.perform(chat(m.key(), chatBody(okModel)).header("Idempotency-Key", idem)).andExpect(status().isOk());
        mvc.perform(chat(m.key(), chatBody(okModel)).header("Idempotency-Key", idem))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.type").value("idempotency_conflict"));

        assertThat(walletMapper.selectById(m.userId()).getBalance())
                .isEqualByComparingTo(new BigDecimal("0.01").subtract(new BigDecimal(EXPECTED_CHARGE)));
        assertThat(ticketsOf(m.userId())).hasSize(1);
    }

    /** 空的、太长的、带中文的幂等键，当场说清楚。原来太长的回 500；空的当真存进库里，从第二次起永远是 409。 */
    @Test
    void anIdempotencyKeyThatCannotBeKeptIs400() throws Exception {
        Member m = memberWithBalance("0.01");
        for (String bad : List.of("", "x".repeat(65), "订单一")) {
            mvc.perform(chat(m.key(), chatBody(okModel)).header("Idempotency-Key", bad))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.message").value("Idempotency-Key must be 1 to 64 ASCII characters"));
        }
        assertThat(ticketsOf(m.userId())).isEmpty();

        String longest = "order 7/" + "x".repeat(56);                          // 64 个字符，中间有空格
        mvc.perform(chat(m.key(), chatBody(okModel)).header("Idempotency-Key", longest)).andExpect(status().isOk());
        assertThat(ticketsOf(m.userId())).singleElement().satisfies(t -> assertThat(t.getIdempotencyKey()).isEqualTo(longest));
    }

    /** 免费的模型：占 0、收 0，没有额度的成员也能用。账照样记，对账照样平。 */
    @Test
    void aFreeModelNeedsNoCredit() throws Exception {
        LlmModel free = catalog.createModel("free-" + System.nanoTime(), 1024);
        catalog.addRoute(free.getId(), catalog.createProvider(free.getName(), upstream.baseUrl(), null).getId(), FakeUpstream.OK_MODEL, 100);
        catalog.addPricing(free.getId(), BigDecimal.ZERO, BigDecimal.ZERO);
        User poor = userService.create("poor_" + System.nanoTime(), null);
        String key = apiKeyService.create(poor.getId(), "t").plaintext();

        mvc.perform(chat(key, chatBody(free.getName()))).andExpect(status().isOk());

        assertThat(ticketsOf(poor.getId())).singleElement().satisfies(t -> {
            assertThat(t.getState()).isEqualTo("SUCCEEDED");
            assertThat(t.getHoldAmount()).isEqualByComparingTo("0");
        });
        assertThat(ledgerMapper.selectList(new LambdaQueryWrapper<LedgerEntry>().eq(LedgerEntry::getUserId, poor.getId())))
                .singleElement().satisfies(e -> assertThat(e.getAmount()).isEqualByComparingTo("0"));
        assertThat(reconciliation.run(poor.getId()).ok()).isTrue();
    }

    @Test
    void rejectsToolsAndUnknownModelsBeforeTouchingMoney() throws Exception {
        Member m = memberWithBalance("0.01");

        mvc.perform(chat(m.key(), "{\"model\":\"" + okModel + "\",\"messages\":[{\"role\":\"user\",\"content\":\"x\"}],\"tools\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"));
        mvc.perform(chat(m.key(), chatBody("no-such-model-" + System.nanoTime())))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.type").value("model_not_found"));

        assertThat(ticketsOf(m.userId())).isEmpty();
        assertThat(walletMapper.selectById(m.userId()).getBalance()).isEqualByComparingTo("0.01");
    }

    @Test
    void oversizedBodyIs413BeforeAnythingElse() throws Exception {
        Member m = memberWithBalance("0.01");
        String huge = chatBody(okModel).replace("hello", "x".repeat(1_100_000));

        mvc.perform(chat(m.key(), huge))
                .andExpect(status().isContentTooLarge())
                .andExpect(jsonPath("$.error.code").value("request_too_large"));
        mvc.perform(post(URI.create("/%761/chat/completions")).header("Authorization", "Bearer " + m.key())   // %76 就是 v，换个写法也躲不掉
                        .contentType(MediaType.APPLICATION_JSON).content(huge))
                .andExpect(status().isContentTooLarge());

        assertThat(ticketsOf(m.userId())).isEmpty();
    }

    @Test
    void v1WithoutAKeyIs401InOpenAiFormat() throws Exception {
        mvc.perform(get("/v1/models"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.type").value("authentication_error"));
    }

    @Test
    void modelsListsOnlySellableModels() throws Exception {
        Member m = memberWithBalance("0.01");
        LlmModel unpriced = catalog.createModel("unpriced-" + System.nanoTime(), 256);   // 没定价，不该出现

        mvc.perform(get("/v1/models").header("Authorization", "Bearer " + m.key()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.object").value("list"))
                .andExpect(jsonPath("$.data[?(@.id == '" + okModel + "')]").exists())
                .andExpect(jsonPath("$.data[?(@.id == '" + unpriced.getName() + "')]").doesNotExist());
    }

    private RequestTicket ticket(String rid) {
        return requestTicketMapper.selectOne(new LambdaQueryWrapper<RequestTicket>().eq(RequestTicket::getRequestId, rid));
    }

    @Test
    void malformedStreamingFlagsAndHiddenInputAreRejectedBeforeReservation() throws Exception {
        Member m = memberWithBalance("0.01");
        String base = chatBody(okModel);
        for (String extra : List.of("\"stream\":\"false\"", "\"max_completion_tokens\":10",
                "\"stream_options\":{}", "\"stream\":true,\"stream_options\":{\"include_usage\":1}")) {
            mvc.perform(chat(m.key(),base.replace("\"max_tokens\":64", "\"max_tokens\":64,"+extra)))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(chat(m.key(),base.replace("\"content\":", "\"extra_content\":\"shadow\",\"content\":")))
                .andExpect(status().isBadRequest());
        mvc.perform(chat(m.key(),base).header("X-Stream-Ref","bad")).andExpect(status().isBadRequest());
        assertThat(ticketsOf(m.userId())).isEmpty();
    }

    private List<RequestTicket> ticketsOf(Long userId) {
        return requestTicketMapper.selectList(new LambdaQueryWrapper<RequestTicket>().eq(RequestTicket::getUserId, userId));
    }
}
