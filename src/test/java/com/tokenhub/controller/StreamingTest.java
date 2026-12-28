package com.tokenhub.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tokenhub.billing.SettlementService;
import com.tokenhub.billing.StopEvidence;
import com.tokenhub.billing.StopSettlements;
import com.tokenhub.common.BizException;
import com.tokenhub.entity.LedgerEntry;
import com.tokenhub.entity.LlmModel;
import com.tokenhub.entity.RequestTicket;
import com.tokenhub.entity.UpstreamAttempt;
import com.tokenhub.entity.Wallet;
import com.tokenhub.mapper.LedgerMapper;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.mapper.UpstreamAttemptMapper;
import com.tokenhub.mapper.WalletMapper;
import com.tokenhub.service.ApiKeyService;
import com.tokenhub.service.ModelCatalogService;
import com.tokenhub.service.ReconciliationService;
import com.tokenhub.service.ReconciliationService.Check;
import com.tokenhub.service.UserService;
import com.tokenhub.service.WalletService;
import com.tokenhub.support.FakeUpstream;
import com.tokenhub.support.StreamingChat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.tokenhub.support.FakeUpstream.OK_MODEL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * 流式计费，照着 docs/api/08 第 6 节一行一行测。
 * 真的开一个端口，成员用真的 HTTP 客户端：MockMvc 没有网络，演不出"人走了"。
 * 两家假上游，A 优先，毛病都出在 A 身上。该收多少钱，测试自己拿价格算，不用被测代码的计算器。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"tokenhub.stream.max-seconds=4", "tokenhub.limits.key-running=2"})
@Timeout(30)                                                                  // 万一哪个流卡住了，别让测试一直等下去
class StreamingTest {

    private static final String MESSAGES = "[{\"role\":\"system\",\"content\":\"你是翻译\"},{\"role\":\"user\",\"content\":\"Introduce 新加坡\"}]";
    /** 估的输入：7 个汉字 × 0.7 + 10 个别的 × 0.22 + 2 条消息 × 3 = 13.1，往上取整。上游报的是 9，不一样，才看得出是按哪个收的。 */
    private static final int EST_PROMPT = 14;
    private static final String WANT_USAGE = "\"stream_options\":{\"include_usage\":true},";

    @LocalServerPort int port;
    @Autowired ModelCatalogService catalog;
    @Autowired UserService userService;
    @Autowired ApiKeyService apiKeyService;
    @Autowired WalletService walletService;
    @Autowired SettlementService settlementService;
    @Autowired StopSettlements stopSettlements;
    @Autowired StopEvidence stopEvidence;
    @Autowired ReconciliationService reconciliation;
    @Autowired WalletMapper walletMapper;
    @Autowired RequestTicketMapper ticketMapper;
    @Autowired UpstreamAttemptMapper attemptMapper;
    @Autowired LedgerMapper ledgerMapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired TransactionTemplate transaction;
    @Autowired com.tokenhub.stream.StreamStops stops;

    private FakeUpstream a;
    private FakeUpstream b;
    private Long userId;
    private String key;
    private BigDecimal seed;

    @BeforeEach
    void twoUpstreamsAndOneMember() throws Exception {
        a = new FakeUpstream();
        b = new FakeUpstream();
        newMember("0.01");
    }

    @AfterEach
    void stop() {
        a.close();
        b.close();
    }

    private void newMember(String balance) {
        seed = new BigDecimal(balance);
        userId = userService.create("st_" + System.nanoTime(), null).getId();
        walletService.grant(userId, seed, "seed-" + userId, "seed");
        key = apiKeyService.create(userId, "t").plaintext();
    }

    /** 建一个模型：先找 A，再找 B，各自怎么表现自己挑。卖价每百万输入 1、输出 2，进价是一半。 */
    private String model(String behaviourOfA, String behaviourOfB) {
        return model(a.baseUrl(), behaviourOfA, behaviourOfB);
    }

    private String model(String addressOfA, String behaviourOfA, String behaviourOfB) {
        long tag = System.nanoTime();
        LlmModel model = catalog.createModel("st-" + tag, 1024);
        catalog.addPricing(model.getId(), BigDecimal.ONE, BigDecimal.TWO);
        Long first = catalog.createProvider("st-a-" + tag, addressOfA, null).getId();
        Long second = catalog.createProvider("st-b-" + tag, b.baseUrl(), null).getId();
        catalog.addRoute(model.getId(), first, behaviourOfA, 10, new BigDecimal("0.5"), BigDecimal.ONE);
        catalog.addRoute(model.getId(), second, behaviourOfB, 20, new BigDecimal("0.5"), BigDecimal.ONE);
        return model.getName();
    }

    private StreamingChat ask(String model) throws Exception {
        return ask(model, "", 1000);
    }

    /** extra：请求体里另外带的东西，比如 WANT_USAGE。 */
    private StreamingChat ask(String model, String extra, int maxTokens) throws Exception {
        return StreamingChat.open("http://127.0.0.1:" + port + "/v1", key, null,
                "{\"model\":\"" + model + "\",\"stream\":true," + extra + "\"messages\":" + MESSAGES + ",\"max_tokens\":" + maxTokens + "}");
    }

    private static BigDecimal price(int promptTokens, int completionTokens) {
        return BigDecimal.valueOf(promptTokens + 2L * completionTokens, 6);    // (输入 × 1 + 输出 × 2) / 1e6
    }

    // ---------- 库里现在是什么样 ----------

    private RequestTicket onlyTicket() {
        List<RequestTicket> tickets = ticketMapper.selectList(new LambdaQueryWrapper<RequestTicket>().eq(RequestTicket::getUserId, userId));
        assertThat(tickets).hasSize(1);
        return tickets.getFirst();
    }

    private List<UpstreamAttempt> attempts() {
        return attemptMapper.selectList(new LambdaQueryWrapper<UpstreamAttempt>()
                .eq(UpstreamAttempt::getRequestId, onlyTicket().getRequestId()).orderByAsc(UpstreamAttempt::getAttemptNo));
    }

    /** 成员已经走了，网关收尾还要一点时间，等一等。 */
    private RequestTicket finishedTicket() {
        await().atMost(Duration.ofSeconds(5)).until(() -> !onlyTicket().getState().equals("IN_FLIGHT"));
        return onlyTicket();
    }

    private int deliveredOnRecord() {
        Integer delivered = onlyTicket().getDeliveredTokens();
        return delivered == null ? 0 : delivered;
    }

    // ---------- 三种结局，各查一遍：单子、调用记录、钱包、流水、对账 ----------

    /** 说完了：按上游报的 9 和 words 收。我们自己数的也写在单子上，谁也不盖住谁。 */
    private void assertPaidByReport(int words) {
        RequestTicket t = onlyTicket();
        assertThat(t.getState()).isEqualTo("SUCCEEDED");
        assertThat(t.getStateReason()).isNull();
        assertThat(t.getUsageSource()).isEqualTo("REPORTED");
        assertThat(t.getDeliveredTokens()).isEqualTo(words);
        assertSentSomething(t);

        UpstreamAttempt last = attempts().getLast();
        assertThat(last.getState()).isEqualTo("COMPLETED");
        assertThat(last.getPromptTokens()).isEqualTo(FakeUpstream.PROMPT_TOKENS);
        assertThat(last.getCompletionTokens()).isEqualTo(words);
        assertThat(last.getCost()).isEqualByComparingTo(BigDecimal.valueOf(45 + 10L * words, 7));   // (9 × 0.5 + words × 1) / 1e6
        assertMoney(price(FakeUpstream.PROMPT_TOKENS, words));
    }

    /** 用户离开或完整无用量，免收输入，输出按保守估算。上游收了我们多少，不知道，所以调用记录上不能有数。 */
    private void assertPaidByCount(String reason, int delivered) {
        RequestTicket t = onlyTicket();
        assertThat(t.getState()).isEqualTo("SUCCEEDED");
        assertThat(t.getStateReason()).matches(reason);
        assertThat(t.getUsageSource()).isEqualTo("ESTIMATED");
        assertThat(t.getDeliveredTokens()).isEqualTo(delivered);
        assertSentSomething(t);

        UpstreamAttempt last = attempts().getLast();
        assertThat(last.getState()).isEqualTo("UNKNOWN");
        assertThat(last.getPromptTokens()).isNull();
        assertThat(last.getCompletionTokens()).isNull();
        assertThat(last.getCost()).isNull();
        int billed = Math.min(t.getMaxOutputTokens(), Math.max(1, (delivered * 70 +
                (FakeUpstream.text(delivered).length() - delivered) * 22) / 100));
        int input = "NO_USAGE".equals(reason) ? 0 : 7; // 7 汉字和 10 个 ASCII 字符，排除消息开销
        assertThat(t.getBilledInputTokens()).isEqualTo(input);
        assertThat(t.getEstimateRule()).isEqualTo(input == 0 ? "OUTPUT_ONLY" : "STOP_TEXT");
        assertThat(t.getBilledOutputTokens()).isEqualTo(billed);
        assertMoney(price(input, billed));
    }

    private void assertInterrupted(String reason, int delivered) {
        RequestTicket t = onlyTicket();
        assertThat(t.getState()).isEqualTo("FAILED");
        assertThat(t.getStateReason()).isEqualTo(reason);
        assertThat(t.getDeliveredTokens()).isEqualTo(delivered);
        assertThat(t.getUsageSource()).isNull();
        assertThat(t.getBilledOutputTokens()).isNull();
        assertMoney(BigDecimal.ZERO);
    }

    private static void assertSentSomething(RequestTicket t) {
        assertThat(t.getIsStream()).isTrue();
        assertThat(t.getEstPromptTokens()).isEqualTo(EST_PROMPT);
        assertThat(t.getFirstContentAt()).isBetween(t.getCreatedAt(), t.getFinishedAt());
    }

    /** 一个字都没给：不收钱。 */
    private void assertNotCharged(String reason) {
        RequestTicket t = onlyTicket();
        assertThat(t.getState()).isEqualTo("FAILED");
        assertThat(t.getStateReason()).isEqualTo(reason);
        assertThat(t.getIsStream()).isTrue();
        assertThat(t.getUsageSource()).isNull();
        assertThat(t.getFirstContentAt()).isNull();                           // 空 = 成员什么都没收到
        assertThat(t.getDeliveredTokens()).isIn(null, 0);
        assertMoney(BigDecimal.ZERO);
    }

    private void assertMoney(BigDecimal charge) {
        assertMoney(charge, nobodyPaidForSomeCall() ? List.of("PLATFORM_PAID") : List.of());
    }

    private void assertMoney(BigDecimal charge, List<String> notices) {
        Wallet wallet = walletMapper.selectById(userId);
        assertThat(wallet.getBalance()).isEqualByComparingTo(seed.subtract(charge));
        assertThat(wallet.getReserved()).isEqualByComparingTo("0");           // 占着的都放开了

        List<LedgerEntry> charges = ledgerMapper.selectList(new LambdaQueryWrapper<LedgerEntry>()
                .eq(LedgerEntry::getUserId, userId).eq(LedgerEntry::getEntryType, "CHARGE"));
        assertThat(charges).hasSize(charge.signum() == 0 ? 0 : 1);            // 最多收一次钱
        charges.forEach(c -> assertThat(c.getAmount()).isEqualByComparingTo(charge.negate()));

        assertThat(reconciliation.run(userId).checks()).filteredOn(c -> !c.ok()).extracting(Check::code).isEqualTo(notices);
    }

    /** 说不清上游收没收钱的调用（写着 UNKNOWN，或者单子都完了它还停在 PREPARED），成员又没替它付过：对账要提醒，别的都得平。估算或停止结算覆盖的是最后那一次。 */
    private boolean nobodyPaidForSomeCall() {
        List<UpstreamAttempt> calls = attempts();
        RequestTicket ticket = onlyTicket();
        if ("ESTIMATED".equals(ticket.getUsageSource()) || "CLIENT_STOP".equals(ticket.getStateReason())) {
            calls = calls.subList(0, calls.size() - 1);
        }
        return calls.stream().anyMatch(c -> List.of("UNKNOWN", "PREPARED").contains(c.getState()));
    }

    // ---------- 成员看到了什么 ----------

    private static void assertWholeAnswer(StreamingChat chat, int words) {
        assertThat(chat.status()).isEqualTo(200);
        assertThat(chat.text()).isEqualTo(FakeUpstream.text(words));          // 一个字不多，一个字不少
        assertThat(chat.finishReason()).isEqualTo("stop");
        assertThat(chat.done()).isTrue();
        assertThat(chat.error()).isNull();
    }

    /** 说到一半断了：最后一段是错误，没有"说完了"，也没有 [DONE]。 */
    private void assertCutOff(StreamingChat chat, String type) {
        assertThat(chat.status()).isEqualTo(200);                             // 状态码早就发出去了，改不了
        assertThat(chat.finishReason()).isNull();
        assertThat(chat.done()).isFalse();
        assertThat(chat.events()).filteredOn(e -> e.contains("\"error\"")).containsExactly(chat.events().getLast());
        assertError(chat.error(), type);
        assertThat(chat.error().path("request_id").asString()).isEqualTo(onlyTicket().getRequestId());
    }

    private static void assertError(JsonNode error, String type) {
        assertThat(error.path("type").asString()).isEqualTo(type);
        assertThat(error.path("code").asString()).isEqualTo(type);
        assertThat(error.path("message").asString()).isNotBlank();
    }

    /** 开口之前就失败了：和非流式一样，状态码加 JSON，虽然请求头里写的是 Accept: text/event-stream。 */
    private static JsonNode assertPlainJsonError(StreamingChat chat, int status) throws Exception {
        assertThat(chat.status()).isEqualTo(status);
        assertThat(chat.header("Content-Type")).startsWith("application/json");
        return chat.json().path("error");
    }

    // ---------- 正常说完 ----------

    @Test
    void aFinishedAnswerIsChargedByTheReportedUsage() throws Exception {
        try (StreamingChat chat = ask(model(OK_MODEL, OK_MODEL))) {
            assertThat(chat.header("Content-Type")).isEqualTo("text/event-stream;charset=UTF-8");
            assertThat(chat.header("X-Request-Id")).isEqualTo(onlyTicket().getRequestId());
            assertThat(chat.header("Cache-Control")).contains("no-store","no-transform");
            assertThat(chat.header("X-Accel-Buffering")).isEqualTo("no");

            chat.readUntil(() -> chat.finishReason() != null);                // 刚看到"说完了"，[DONE] 还没收
            assertPaidByReport(5);                                            // 钱已经结清了

            chat.readAll();
            assertWholeAnswer(chat, 5);
        }
        assertThat(b.requests()).isZero();
    }

    /** 先结账，再说"说完了"。把他的钱包锁住，账就结不了：字都到了，"说完了"不能到；锁一放，才到。 */
    @Test
    void theEndIsHeldBackUntilTheMoneyIsSettled() throws Exception {
        a.speak(5, 100);
        try (ExecutorService another = Executors.newVirtualThreadPerTaskExecutor(); StreamingChat chat = ask(model(OK_MODEL, OK_MODEL))) {
            Future<Boolean> end = transaction.execute(t -> {
                jdbc.queryForMap("select balance from user_wallets where user_id = ? for update", userId);
                Future<Boolean> reading = another.submit(() -> chat.readUntil(() -> chat.finishReason() != null));
                await().pollDelay(Duration.ofSeconds(1)).until(() -> true);   // 上游半秒多就说完了，等够 1 秒
                assertThat(chat.text()).isEqualTo(FakeUpstream.text(5));
                assertThat(reading.isDone()).isFalse();
                return reading;
            });
            assertThat(end.get()).isTrue();
            assertPaidByReport(5);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {OK_MODEL, FakeUpstream.OPENAI_STYLE_MODEL, FakeUpstream.RUNNING_USAGE_MODEL})   // 用量和"说完了"在同一段；用量单独一段；每一段都报一次，用最后一次的
    void aMemberWhoDidNotAskForUsageNeverSeesIt(String style) throws Exception {
        String options = style.equals(OK_MODEL) ? "" : "\"stream_options\":{\"include_usage\":false},";   // 一个没写，一个写了不要
        try (StreamingChat chat = ask(model(style, OK_MODEL), options, 1000)) {
            chat.readAll();
            assertThat(chat.events()).noneMatch(e -> e.contains("\"usage\"")).noneMatch(e -> e.contains("\"choices\":[]"));
            assertWholeAnswer(chat, 5);
        }
        assertPaidByReport(5);                                                // 他没要，我们自己照样要了
    }

    @ParameterizedTest
    @ValueSource(strings = {OK_MODEL, FakeUpstream.OPENAI_STYLE_MODEL, FakeUpstream.RUNNING_USAGE_MODEL})
    void aMemberWhoAskedForUsageGetsEveryPieceUntouched(String style) throws Exception {
        try (StreamingChat chat = ask(model(style, OK_MODEL), WANT_USAGE, 1000)) {
            chat.readAll();
            assertThat(chat.events()).isEqualTo(a.sent());                    // 上游发了什么，就是什么
            assertWholeAnswer(chat, 5);
        }
        assertPaidByReport(5);
    }

    /** 用量收到了，就是说完了。[DONE] 没来，不算断。 */
    @Test
    void usageWithoutDoneStillCountsAsFinished() throws Exception {
        try (StreamingChat chat = ask(model(FakeUpstream.CUT_AFTER_USAGE_MODEL, OK_MODEL))) {
            chat.readAll();
            assertWholeAnswer(chat, 5);
        }
        assertPaidByReport(5);
    }

    /** 说完了，[DONE] 也来了，就是没报用量：成员拿到的是完整的回答，按发出去的收。 */
    @ParameterizedTest
    @ValueSource(strings = {FakeUpstream.NO_USAGE_MODEL, FakeUpstream.NULL_USAGE_MODEL, FakeUpstream.ZERO_USAGE_MODEL, FakeUpstream.ZERO_OUTPUT_MODEL})
    void finishedWithoutUsageIsChargedByWhatWasSent(String behaviour) throws Exception {
        try (StreamingChat chat = ask(model(behaviour, OK_MODEL))) {
            chat.readAll();
            assertWholeAnswer(chat, 5);
        }
        assertPaidByCount("NO_USAGE", 5);
    }

    @Test
    void partialUsageDoesNotPriceLaterContent() throws Exception {
        // Only the first of five chunks reported usage. The final frame has no usage.
        try (StreamingChat chat = ask(model(FakeUpstream.PARTIAL_USAGE_MODEL, OK_MODEL), WANT_USAGE, 32)) {
            chat.readAll();
            assertWholeAnswer(chat, 5);
        }
        assertPaidByCount("NO_USAGE", 5);
    }

    @Test
    void priceChangeWhileStreamingKeepsOriginalVersion() throws Exception {
        a.speak(5,120);
        String m=model(OK_MODEL,OK_MODEL);
        try (StreamingChat chat=ask(m)) {
            chat.readWords(1);
            RequestTicket ticket=onlyTicket();
            assertThat(walletMapper.selectById(userId).getReserved()).isEqualByComparingTo(ticket.getHoldAmount());
            catalog.addPricing(ticket.getModelId(),new BigDecimal("99.000001"),new BigDecimal("88.000002"));
            chat.readAll();
            assertWholeAnswer(chat,5);
        }
        assertPaidByReport(5);
    }

    @Test
    void twelveStreamsOnOneWalletSettleByTheirOwnUsage() throws Exception {
        String full=model(OK_MODEL,OK_MODEL);
        String cut=model(FakeUpstream.CUT_MODEL,OK_MODEL);
        List<Future<Integer>> responses=new java.util.ArrayList<>();
        try (var workers=Executors.newVirtualThreadPerTaskExecutor()) {
            var gate=new java.util.concurrent.CountDownLatch(1);
            for(int i=0;i<12;i++){
                String credential=apiKeyService.create(userId,"s"+i).plaintext();
                boolean partial=i%2==1;
                String body="""
                    {"model":"%s","stream":true,"messages":%s,"max_tokens":32}
                    """.formatted(partial?cut:full,MESSAGES);
                responses.add(workers.submit(()->{
                    gate.await();
                    try(var chat=StreamingChat.open("http://127.0.0.1:"+port+"/v1",credential,"same-per-key",body)){
                        chat.readAll();
                        assertThat(chat.status()).isEqualTo(200);
                        assertThat(chat.text()).isEqualTo(FakeUpstream.text(partial?3:5));
                        assertThat(chat.done()).isEqualTo(!partial);
                        return partial?3:5;
                    }
                }));
            }
            gate.countDown();
            for (var response:responses) assertThat(response.get()).isIn(3,5);
        }
        Wallet w=walletMapper.selectById(userId);
        assertThat(w.getReserved()).isEqualByComparingTo("0");
        assertThat(seed.subtract(w.getBalance())).isEqualByComparingTo(price(9, 5).multiply(BigDecimal.valueOf(6)));
        assertThat(jdbc.queryForObject("select count(*) from wallet_ledger where user_id=? and entry_type='CHARGE'",Integer.class,userId)).isEqualTo(6);
        assertThat(jdbc.queryForObject("""
                select count(*) from requests where user_id=? and state='FAILED'
                and state_reason='UPSTREAM_BROKEN' and delivered_tokens=3
                """, Integer.class, userId)).isEqualTo(6);
        assertThat(reconciliation.run(userId).ok()).isTrue();
    }

    /** 真的没话说：一个字都没有，用量报的是输入 9、输出 0。这也是好好说完了，只收输入的钱。 */
    @Test
    void anAnswerWithoutAWordCostsTheQuestionOnly() throws Exception {
        try (StreamingChat chat = ask(model(FakeUpstream.NOTHING_TO_SAY_MODEL, OK_MODEL))) {
            chat.readAll();
            assertWholeAnswer(chat, 0);
        }
        assertPaidByReport(0);
        assertThat(b.requests()).isZero();
    }

    /** 话说完了，用量还没到就断线：回答是完整的，不能跟他说没说完。 */
    @Test
    void aLineThatBreaksAfterTheLastWordDoesNotSpoilTheAnswer() throws Exception {
        try (StreamingChat chat = ask(model(FakeUpstream.CUT_BEFORE_USAGE_MODEL, OK_MODEL))) {
            chat.readAll();
            assertWholeAnswer(chat, 5);
        }
        assertPaidByCount("NO_USAGE", 5);
        assertThat(attempts()).extracting(UpstreamAttempt::getErrorType).containsExactly("BROKEN");
    }

    /** 单帧应拆成正文和结束标记。正文只发送一次，按实际写出的文字估算。 */
    @Test
    void anAnswerInOnePieceIsNotFree() throws Exception {
        try (StreamingChat chat = ask(model(FakeUpstream.ONE_PIECE_MODEL, OK_MODEL))) {
            chat.readAll();
            assertWholeAnswer(chat, 5);
            assertThat(chat.words()).isEqualTo(1);                            // 就这一段
        }
        assertPaidByCount("NO_USAGE", 5);                                     // 字1字2字3字4字5：5 × 0.7 + 5 × 0.22 = 4.6
    }

    /** 锁住钱包让结算等待。单帧的正文应已可读，结束标记则必须等待结账。 */
    @Test
    void aSingleFrameWritesItsTextBeforeChargingAndItsEndAfterCharging() throws Exception {
        a.speak(5, 300);                                                      // 0.3 秒才开口，在那之前把钱包锁住
        String m = model(FakeUpstream.ONE_PIECE_MODEL, OK_MODEL);
        try (ExecutorService another = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<StreamingChat> asking = another.submit(() -> {
                StreamingChat chat = ask(m);
                chat.readWords(1);
                return chat;
            });
            await().pollInterval(Duration.ofMillis(10)).until(() -> a.requests() == 1);
            transaction.executeWithoutResult(t -> {
                jdbc.queryForMap("select balance from user_wallets where user_id = ? for update", userId);
                await().pollDelay(Duration.ofSeconds(1)).until(() -> true);
                assertThat(asking.isDone()).isTrue();
                assertThat(asking.resultNow().text()).isEqualTo(FakeUpstream.text(5));
                assertThat(asking.resultNow().finishReason()).isNull();
                assertThat(onlyTicket().getState()).isEqualTo("IN_FLIGHT");
                assertThat(deliveredOnRecord()).isEqualTo(5);
            });
            try (StreamingChat chat = asking.get()) {
                chat.readAll();
                assertWholeAnswer(chat, 5);
            }
        }
        assertPaidByCount("NO_USAGE", 5);
    }

    /** ": keep-alive" 和空行不是内容，但是收到它们就说明上游还活着：开口之前、说完之前各停了 1.2 秒，超过"1 秒没动静"，也不能掐。 */
    @Test
    void commentLinesShowThatTheUpstreamIsStillAlive() throws Exception {
        a.speak(1, 1200);
        try (StreamingChat chat = ask(model(FakeUpstream.KEEP_ALIVE_MODEL, OK_MODEL))) {
            chat.readAll();
            assertWholeAnswer(chat, 1);
        }
        assertPaidByReport(1);
        assertThat(b.requests()).isZero();
    }

    // ---------- 说到一半断了，而且开口以后不再换 ----------

    @ParameterizedTest
    @CsvSource({
            FakeUpstream.CUT_MODEL + ", UPSTREAM_BROKEN, BROKEN, upstream_error",
            FakeUpstream.ENDS_EARLY_MODEL + ", UPSTREAM_BROKEN, BROKEN, upstream_error",
            FakeUpstream.ERROR_PIECE_MODEL + ", UPSTREAM_BROKEN, BROKEN, upstream_error",
            FakeUpstream.RUNNING_USAGE_CUT_MODEL + ", UPSTREAM_BROKEN, BROKEN, upstream_error",   // 光有用量，没说完，还是一半
            FakeUpstream.NOT_JSON_MODEL + ", UPSTREAM_BAD_RESPONSE, BAD_RESPONSE, upstream_error",
            FakeUpstream.STALL_MODEL + ", UPSTREAM_STALLED, STALLED, upstream_timeout"})
    void cutOffMidwayIsFreeAndNobodyElseIsTried(String behaviour, String reason, String attemptError, String shown) throws Exception {
        try (StreamingChat chat = ask(model(behaviour, OK_MODEL))) {
            chat.readAll();
            assertThat(chat.text()).isEqualTo(FakeUpstream.text(3));
            assertCutOff(chat, shown);
            assertThat(chat.events()).hasSize(1 + 3 + 1);                     // 报身份、3 个字、错误，没有别的漏过来
        }
        assertInterrupted(reason, 3);
        assertThat(attempts()).extracting(UpstreamAttempt::getErrorType).containsExactly(attemptError);
        assertThat(b.requests()).isZero();
    }

    /** 会思考的模型先发思考过程，那也是字：算开口，所以不能再换；保留交付计数，异常中断免收。 */
    @Test
    void thinkingOutLoudCounts() throws Exception {
        try (StreamingChat chat = ask(model(FakeUpstream.THINKING_MODEL, OK_MODEL))) {
            chat.readAll();
            assertCutOff(chat, "upstream_error");
            assertThat(chat.words()).isEqualTo(3);
        }
        assertInterrupted("UPSTREAM_BROKEN", 3);
        assertThat(b.requests()).isZero();
    }

    @Test
    void aStreamThatRunsTooLongIsFree() throws Exception {
        a.speak(500, 20);                                                     // 要说 10 秒，最多给 4 秒
        long start = System.nanoTime();
        try (StreamingChat chat = ask(model(OK_MODEL, OK_MODEL))) {
            chat.readAll();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofSeconds(3), Duration.ofSeconds(8));
            assertCutOff(chat, "upstream_timeout");
            assertInterrupted("UPSTREAM_TIMEOUT", chat.words());              // 网关数的，和成员收到的一样多
        }
        assertThat(a.hungUpAfter()).as("上游应该看到连接断了").isNotNull();
    }

    /** 万一上游把好几十个 token 塞在一段里，不能只算 1 个。 */
    @Test
    void aPieceFullOfTokensIsCountedByItsLength() throws Exception {
        try (StreamingChat chat = ask(model(FakeUpstream.LONG_PIECES_MODEL, OK_MODEL))) {
            chat.readAll();
            assertThat(chat.text()).hasSize(300);
        }
        int delivered = onlyTicket().getDeliveredTokens();
        assertThat(delivered).isBetween(200, 220);                            // 300 个汉字 × 0.7 = 210
        assertInterrupted("UPSTREAM_BROKEN", delivered);
    }

    @Test
    void anEstimateNeverChargesMoreThanTheHold() throws Exception {
        try (StreamingChat chat = ask(model(FakeUpstream.NO_USAGE_MODEL, OK_MODEL), "", 1)) {
            chat.readAll();
        }
        assertThat(onlyTicket().getBilledOutputTokens()).isEqualTo(1);
        assertMoney(price(0, 1));
    }

    // ---------- 还没开口就坏了：换下一家 ----------

    @ParameterizedTest
    @CsvSource({
            FakeUpstream.CUT_BEFORE_WORDS_MODEL + ", UNKNOWN, BROKEN",
            FakeUpstream.STALL_BEFORE_WORDS_MODEL + ", UNKNOWN, STALLED",
            FakeUpstream.HANG_MODEL + ", UNKNOWN, STALLED",                   // 只有响应头
            FakeUpstream.MUTE_MODEL + ", UNKNOWN, STALLED",                   // 连响应头都没有
            FakeUpstream.HTML_MODEL + ", UNKNOWN, BROKEN|BAD_RESPONSE",
            FakeUpstream.FAIL_MODEL + ", FAILED, BAD_STATUS",
            "refused, FAILED, UNREACHABLE"})
    void anUpstreamThatFailsBeforeItsFirstWordIsReplacedUnnoticed(String behaviour, String attemptState, String attemptError) throws Exception {
        String addressOfA = a.baseUrl();
        if (behaviour.equals("refused")) {
            a.close();                                                        // 端口没人听了
        }
        try (StreamingChat chat = ask(model(addressOfA, behaviour, OK_MODEL), WANT_USAGE, 1000)) {
            chat.readAll();
            assertThat(chat.events()).isEqualTo(b.sent());                    // 从头到尾只有 B 说的，A 报的那句身份没有漏出来
            assertWholeAnswer(chat, 5);
        }
        assertThat(attempts()).extracting(UpstreamAttempt::getState).containsExactly(attemptState, "COMPLETED");
        assertThat(attempts().getFirst().getErrorType()).matches(attemptError);
        assertPaidByReport(5);
    }

    @Test
    void whenNobodySaysAWordItIsAPlainJsonErrorAndFree() throws Exception {
        try (StreamingChat chat = ask(model(FakeUpstream.CUT_BEFORE_WORDS_MODEL, FakeUpstream.FAIL_MODEL))) {
            JsonNode error = assertPlainJsonError(chat, 502);
            assertError(error, "upstream_error");
            assertThat(error.path("request_id").asString()).isEqualTo(onlyTicket().getRequestId());
        }
        assertNotCharged("UPSTREAM_BAD_STATUS");                              // 最后一家是怎么失败的
        assertThat(attempts()).extracting(UpstreamAttempt::getState).containsExactly("UNKNOWN", "FAILED");
    }

    /** 一直有动静，就是不开口，到了总时限：没时间了，不换，回 504。 */
    @Test
    void runningOutOfTimeBeforeTheFirstWordIs504AndNobodyElseIsTried() throws Exception {
        a.speak(1, 10_000);
        try (StreamingChat chat = ask(model(FakeUpstream.KEEP_ALIVE_MODEL, OK_MODEL))) {
            assertError(assertPlainJsonError(chat, 504), "upstream_timeout");
        }
        assertThat(b.requests()).isZero();
        assertThat(attempts()).extracting(UpstreamAttempt::getErrorType).containsExactly("TIMEOUT");
        assertNotCharged("UPSTREAM_TIMEOUT");
    }

    // ---------- 成员中途走了 ----------

    @Test
    void stopWithFinalUsageSettlesImmediatelyBySupplierReceipt() throws Exception {
        String m = model(FakeUpstream.SLOW_TAIL_MODEL, OK_MODEL);
        try (StreamingChat chat = ask(m, WANT_USAGE, 1000)) {
            assertThat(chat.readWords(1)).isTrue();
            assertThat(chat.text()).isEqualTo("正文只发送一次");
            await().pollInterval(Duration.ofMillis(10)).until(() -> deliveredOnRecord() > 0);
            assertThat(stops.request(onlyTicket().getRequestId(), userId)).isTrue();
            chat.readAll();
            assertThat(chat.words()).isEqualTo(1);
            assertThat(chat.events()).noneMatch(e -> e.contains("\"prompt_tokens\""));
            assertThat(chat.finishReason()).isNull();
            assertThat(chat.done()).isFalse();
        }
        RequestTicket ticket = finishedTicket();
        assertThat(ticket.getState()).isEqualTo("SUCCEEDED");
        assertThat(ticket.getStateReason()).isEqualTo("CLIENT_STOP");
        assertThat(ticket.getUsageSource()).isEqualTo("REPORTED");
        assertThat(ticket.getEstimateRule()).isEqualTo("STOP_RECEIPT");
        assertThat(ticket.getDeliveredTokens()).isEqualTo(5);
        assertThat(ticket.getBilledInputTokens()).isEqualTo(2);
        assertThat(ticket.getBilledOutputTokens()).isEqualTo(1);
        UpstreamAttempt attempt = attempts().getLast();
        assertThat(attempt.getState()).isEqualTo("UNKNOWN");
        assertThat(attempt.getErrorType()).isEqualTo("CLIENT_STOP");
        assertThat(attempt.getPromptTokens()).isEqualTo(2);
        assertThat(attempt.getCompletionTokens()).isEqualTo(1);
        assertThat(attempt.getCost()).isEqualByComparingTo("0.000002");
        assertMoney(price(2, 1));
    }

    /** 生成已停止，客户端收到终态，但用户仍持有原来的预留，未产生扣款。 */
    private RequestTicket pendingStop() {
        RequestTicket ticket = onlyTicket();
        assertThat(ticket.getState()).isEqualTo("IN_FLIGHT");
        assertThat(ticket.getStateReason()).isEqualTo("AWAITING_USAGE");
        assertThat(ticket.getFinishedAt()).isNull();
        assertThat(ticket.getUsageSource()).isNull();
        assertThat(ticket.getBilledInputTokens()).isNull();
        assertThat(ticket.getBilledOutputTokens()).isNull();
        assertThat(jdbc.queryForObject("select settle_by > now(3) from requests where request_id=?",
                Integer.class, ticket.getRequestId())).isOne();
        Wallet wallet = walletMapper.selectById(userId);
        assertThat(wallet.getBalance()).isEqualByComparingTo(seed);
        assertThat(wallet.getReserved()).isEqualByComparingTo(ticket.getHoldAmount()).isPositive();
        assertThat(jdbc.queryForObject("select count(*) from wallet_ledger where user_id=? and entry_type='CHARGE'",
                Integer.class, userId)).isZero();
        assertThat(reconciliation.run(userId).ok()).isTrue();
        return ticket;
    }

    // 测试环境停用了调度任务。只移动这张单的截止时间，不等待真实账期。
    private RequestTicket settleExpiredStop() {
        String rid = pendingStop().getRequestId();
        assertThat(stopSettlements.resolve(rid)).isFalse();
        assertThat(jdbc.update("update requests set settle_by=now(3)-interval 1 second where request_id=?", rid)).isOne();
        assertThat(stopSettlements.resolve(rid)).isTrue();
        assertThat(stopSettlements.resolve(rid)).isFalse();
        return finishedTicket();
    }

    @Test
    void flashXStopsUseOnlyReplayableTextForBpeAndDoNotGuessFromTheNumberOfFrames() throws Exception {
        a.speak(500, 45);
        String rid;
        int words;
        try (StreamingChat chat = ask(model("glm-4-flashx-250414", OK_MODEL))) {
            assertThat(chat.readWords(3)).isTrue();
            rid=onlyTicket().getRequestId();
            assertThat(stops.request(rid,userId)).isTrue();
            chat.readAll();
            assertCutOff(chat,"client_stop");
            words=chat.words();
            assertThat(pendingStop().getDeliveredTokens()).isEqualTo(words);
        }
        var messages=new tools.jackson.databind.json.JsonMapper().readTree(MESSAGES);
        var expected=com.tokenhub.billing.GlmTokenizer.estimate(messages,FakeUpstream.text(words));
        assertThat(expected.output()).isGreaterThan(words);
        assertThat(stopSettlements.resolve(rid)).isFalse();
        jdbc.update("update requests set settle_by=now(3)-interval 1 second where request_id=?",rid);
        assertThat(stopSettlements.resolve(rid)).isTrue();
        assertThat(stopSettlements.resolve(rid)).isFalse();
        assertThat(finishedTicket().getEstimateRule()).isEqualTo("STOP_BPE");
        assertThat(finishedTicket().getBilledOutputTokens()).isEqualTo(expected.output());
        assertMoney(price(expected.input(),expected.output()));
    }

    private UpstreamAttempt stopWithoutReceipt() throws Exception {
        a.speak(500, 50);
        try (StreamingChat chat = ask(model(OK_MODEL, OK_MODEL))) {
            assertThat(chat.readWords(2)).isTrue();
            // 上游还在生成。即使调用号、模型和响应 ID 都正确，也不能抢先入账。
            String attemptId = attempts().getLast().getAttemptId();
            assertThatThrownBy(() -> stopEvidence.submit(
                    new StopEvidence.Detail(attemptId, "chatcmpl-fake", OK_MODEL, 9, 80, "0.0000845"), userId))
                    .isInstanceOf(BizException.class);
            assertThat(stops.request(onlyTicket().getRequestId(), userId)).isTrue();
            chat.readAll();
            assertCutOff(chat, "client_stop");
            assertThat(pendingStop().getDeliveredTokens()).isEqualTo(chat.words());
        }
        UpstreamAttempt attempt = attempts().getLast();
        assertThat(attempt.getState()).isEqualTo("UNKNOWN");
        assertThat(attempt.getErrorType()).isEqualTo("CLIENT_STOP");
        assertThat(attempt.getProviderResponseId()).isEqualTo("chatcmpl-fake");
        return attempt;
    }

    private static StopEvidence.Detail detail(UpstreamAttempt attempt) {
        return new StopEvidence.Detail(attempt.getAttemptId(), attempt.getProviderResponseId(),
                attempt.getUpstreamModel(), 9, 80, "0.0000845");
    }

    @Test
    void stoppedAnswerIsReplayableWhileWaitingAndARealReceiptCanExceedVisibleOutput() throws Exception {
        UpstreamAttempt attempt = stopWithoutReceipt();
        String rid = attempt.getRequestId();
        String before = replay(rid, 0, 200);
        assertThat(before).contains("client_stop").doesNotContain("[DONE]");
        assertThat(stops.request(rid, userId)).isFalse();
        assertThat(recovery.finish(rid).name()).isEqualTo("ALREADY_FINISHED");
        assertThat(stopSettlements.resolve(rid)).isFalse();
        int delivered = pendingStop().getDeliveredTokens();
        assertThat(delivered).isLessThan(80);

        String attemptId = attempt.getAttemptId();
        String response = attempt.getProviderResponseId();
        String model = attempt.getUpstreamModel();
        for (var invalid : List.of(
                new StopEvidence.Detail(attemptId, "other-response", model, 9, 80, "0.0000845"),
                new StopEvidence.Detail(attemptId, response, "wrong-model", 9, 80, "0.0000845"),
                new StopEvidence.Detail(attemptId, response, model, 9, 1001, "0.0010055"))) {
            assertThatThrownBy(() -> stopEvidence.submit(invalid, userId)).isInstanceOf(BizException.class);
        }
        pendingStop();
        StopEvidence.Detail receipt = detail(attempt);
        var first = stopEvidence.submit(receipt, userId);
        assertThat(first.accepted()).isTrue();
        assertThat(first.replayed()).isFalse();
        assertThat(stopEvidence.submit(receipt, userId).replayed()).isTrue();
        assertThatThrownBy(() -> stopEvidence.submit(
                new StopEvidence.Detail(attemptId, response, model, 9, 81, "0.0000855"), userId))
                .isInstanceOf(BizException.class);

        // 回执在截止前已入库。即使任务调度晚到，也不能退回估算。
        jdbc.update("update requests set settle_by=now(3)-interval 1 second where request_id=?", rid);
        // 两个节点同时捞到这一单，也只有一个可以执行扣款。
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Boolean> workerOne = pool.submit(() -> stopSettlements.resolve(rid));
            Future<Boolean> workerTwo = pool.submit(() -> stopSettlements.resolve(rid));
            assertThat(List.of(workerOne.get(), workerTwo.get())).containsExactlyInAnyOrder(true, false);
        }
        RequestTicket ticket = finishedTicket();
        assertThat(ticket.getState()).isEqualTo("SUCCEEDED");
        assertThat(ticket.getStateReason()).isEqualTo("CLIENT_STOP");
        assertThat(ticket.getUsageSource()).isEqualTo("REPORTED");
        assertThat(ticket.getEstimateRule()).isEqualTo("STOP_STATEMENT");
        assertThat(ticket.getBilledInputTokens()).isEqualTo(9);
        assertThat(ticket.getBilledOutputTokens()).isEqualTo(80);
        assertThat(ticket.getDeliveredTokens()).isEqualTo(delivered);
        assertThat(replay(rid, 0, 200)).isEqualTo(before);
        assertThat(stopSettlements.resolve(rid)).isFalse();
        assertThat(a.requests()).isOne();
        assertThat(b.requests()).isZero();
        assertMoney(price(9, 80));
    }

    @Test
    void deadlineRejectsLateReceiptEvenBeforeTheWorkerRunsAndFallbackIsFinal() throws Exception {
        UpstreamAttempt attempt = stopWithoutReceipt();
        String rid = attempt.getRequestId();
        StopEvidence.Detail late = detail(attempt);
        int delivered = pendingStop().getDeliveredTokens();
        jdbc.update("update requests set settle_by=now(3)-interval 1 second where request_id=?", rid);
        assertThatThrownBy(() -> stopEvidence.submit(late, userId)).isInstanceOf(BizException.class);
        assertThat(stopSettlements.resolve(rid)).isTrue();
        assertPaidByCount("CLIENT_STOP", delivered);
        assertThatThrownBy(() -> stopEvidence.submit(late, userId)).isInstanceOf(BizException.class);
        assertThat(stopSettlements.resolve(rid)).isFalse();
        assertThat(replay(rid, 0, 200)).contains("client_stop").doesNotContain("[DONE]");
        assertPaidByCount("CLIENT_STOP", delivered);
    }

    @Test
    void acceptedRemoteStopWinsOverFinalizationBeforeTheNextPoll() throws Exception {
        a.speak(8, 50);
        int receivedAtEnd;
        try (StreamingChat chat = ask(model(FakeUpstream.NO_USAGE_MODEL, OK_MODEL))) {
            chat.readWords(2);
            String rid = onlyTicket().getRequestId();
            // Independent registry on a peer. The owner may still be waiting for the polling job.
            var peer = new com.tokenhub.stream.StreamStops(jdbc, event -> {},
                    new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
            assertThat(peer.request(rid, userId)).isTrue();
            assertThat(onlyTicket().getStateReason()).isIn("STOPPING","AWAITING_USAGE");
            assertThat(ticketMapper.checkpoint(rid, 999)).isZero();
            assertThat(stops.beginFinalization(rid)).isFalse();
            chat.readAll();
            receivedAtEnd = chat.words();
            assertThat(chat.done()).isFalse();
            assertThat(chat.error().path("code").asString()).isEqualTo("client_stop");
            String replayed = replay(rid, 0, 200);
            assertThat(replayed).contains("client_stop").doesNotContain("[DONE]");
            assertThat(replayed.split("字", -1).length - 1).isEqualTo(receivedAtEnd);
        }
        int delivered = settleExpiredStop().getDeliveredTokens();
        assertThat(delivered).isEqualTo(receivedAtEnd).isBetween(2, 8);
        assertPaidByCount("CLIENT_STOP", delivered);
    }

    @Test
    void onlyOwnerCanStopAndOnlyOnce() throws Exception {
        a.speak(500, 50);
        try (StreamingChat chat = ask(model(OK_MODEL, OK_MODEL))) {
            chat.readWords(4);
            String rid = onlyTicket().getRequestId();
            assertThat(stops.request(rid, userId + 1)).isFalse();
            assertThat(stops.request(rid, userId)).isTrue();
            assertThat(stops.request(rid, userId)).isFalse();
            chat.readAll();
            assertThat(chat.done()).isFalse();
            int delivered = settleExpiredStop().getDeliveredTokens();
            assertThat(delivered).isBetween(4, 50);
            assertPaidByCount("CLIENT_STOP", delivered);
            assertThat(stops.request(rid, userId)).isFalse();
        }
    }

    @Test
    void aLostConnectionKeepsGeneratingAndIsChargedOnceForTheRetrievableAnswer() throws Exception {
        a.speak(16,40);
        try (StreamingChat chat=ask(model(OK_MODEL,OK_MODEL))) {
            assertThat(chat.readWords(5)).isTrue();
        }
        String rid=finishedTicket().getRequestId();
        assertPaidByReport(16);
        String result=replay(rid,0,200);
        assertThat(result).contains("id: 1\n","data: [DONE]").doesNotContain("error");
        assertThat(replay(rid,2,200)).isEqualTo(result.substring(result.indexOf("id: 3\n")));
        assertThat(replay(rid,0,200)).isEqualTo(result);
        replay(rid,999999,400);
        replay(rid,1500,409);
        assertThat(a.requests()).isEqualTo(1);
        assertThat(b.requests()).isZero();
        assertPaidByReport(16);
    }

    private String replay(String rid, int after, int status) throws Exception {
        var req=java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                "http://127.0.0.1:"+port+"/v1/streams/"+rid+"?after="+after))
                .header("Authorization","Bearer "+key).timeout(Duration.ofSeconds(5)).GET().build();
        try (var client=java.net.http.HttpClient.newHttpClient()) {
            var response=client.send(req,java.net.http.HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(status);
            return response.body();
        }
    }

    @Autowired com.tokenhub.stream.ReplayStore replayStore;
    @Autowired com.tokenhub.billing.RecoveryService recovery;

    @Test
    void missingReplayStorageNeverGivesASuccessfulPaidAnswer() throws Exception {
        // Trigger a real storage collision during generation, without mocking settlement.
        a.speak(8,120);
        try (StreamingChat chat=ask(model(OK_MODEL,OK_MODEL))) {
            chat.readWords(1);
            String id=onlyTicket().getRequestId();
            jdbc.update("insert into stream_pages values (?,3,3,0,?)", id,new byte[64]);
            chat.readAll();
            assertThat(chat.done()).isFalse();
            assertThat(chat.error().path("code").asString()).isEqualTo("internal_error");
            assertThat(finishedTicket().getState()).isEqualTo("FAILED");
            assertThat(onlyTicket().getStateReason()).isEqualTo("STORAGE_ERROR");
            assertMoney(BigDecimal.ZERO);
        }
    }

    @Test
    void anotherKeyUnderSameUserCannotReadOrStopTheStream() throws Exception {
        a.speak(10,65);
        try (StreamingChat chat=ask(model(OK_MODEL,OK_MODEL))) {
            chat.readWords(1);
            String id=onlyTicket().getRequestId();
            String original=key;
            key=apiKeyService.create(userId,"unrelated").plaintext();
            replay(id,0,404);
            assertThat(stopWithKey(id,key)).isEqualTo(404);
            assertThat(stopWithKey(id,original)).isEqualTo(200);
            chat.readAll();
            assertThat(chat.done()).isFalse();
            assertThat(settleExpiredStop().getStateReason()).isEqualTo("CLIENT_STOP");
        }
    }

    private int stopWithKey(String id,String token) throws Exception {
        var req=java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                "http://127.0.0.1:"+port+"/v1/streams/"+id+"/stop"))
                .header("Authorization","Bearer "+token).timeout(Duration.ofSeconds(5))
                .POST(java.net.http.HttpRequest.BodyPublishers.noBody()).build();
        try (var client=java.net.http.HttpClient.newHttpClient()) {
            return client.send(req,java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    @Test
    void expiredContentCannotBeReadEvenBeforePurgeAndItsReceiptRemains() throws Exception {
        a.speak(4,10);
        try (StreamingChat chat=ask(model(OK_MODEL,OK_MODEL))) { chat.readAll(); }
        String id=finishedTicket().getRequestId();
        assertThat(replay(id,0,200)).contains("[DONE]");
        jdbc.update("""
                update requests set created_at=created_at-interval 25 hour,first_content_at=first_content_at-interval 25 hour,
                last_checkpoint_at=last_checkpoint_at-interval 25 hour,finished_at=finished_at-interval 25 hour where request_id=?
                """,id);
        replay(id,0,410);
        assertPaidByReport(4);
        replayStore.expire();
        assertThat(jdbc.queryForObject("select count(*) from stream_pages where request_id=?", Integer.class, id)).isZero();
        replay(id,0,410);
        assertPaidByReport(4);
    }

    @ParameterizedTest
    @ValueSource(strings = {OK_MODEL, FakeUpstream.ONE_PIECE_MODEL, FakeUpstream.SLOW_TAIL_MODEL})
    void disconnectBeforeHeadersDoesNotCancelACommittedGeneration(String style) throws Exception {
        a.speak(5, 250);                                                      // 第一个字 0.25 秒以后才来
        String m = model(style, OK_MODEL);
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoLinger(true, 0);
            byte[] body = ("{\"model\":\"" + m + "\",\"stream\":true,\"messages\":" + MESSAGES + "}").getBytes(StandardCharsets.UTF_8);
            socket.getOutputStream().write(("POST /v1/chat/completions HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer " + key
                    + "\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().write(body);
            await().pollInterval(Duration.ofMillis(10)).until(() -> a.requests() == 1);
        }                                                                     // 问题问出去了，不等回答，挂断

        RequestTicket t=finishedTicket();
        assertThat(t.getState()).isEqualTo("SUCCEEDED");
        assertThat(replay(t.getRequestId(),0,200)).contains("[DONE]");
        if (style.equals(OK_MODEL)) assertPaidByReport(5);
        if (style.equals(FakeUpstream.SLOW_TAIL_MODEL)) {
            assertThat(attempts().getLast().getCost()).isEqualByComparingTo("0.000002");
            assertMoney(price(2,1));
        }
        if (style.equals(FakeUpstream.ONE_PIECE_MODEL)) assertPaidByCount("NO_USAGE",t.getDeliveredTokens());
    }

    @Test
    void membersWhoLeaveDoNotMakeTheUpstreamLookBroken() throws Exception {
        a.speak(8, 30);
        String m=model(OK_MODEL,OK_MODEL);
        for(int i=0;i<4;i++) {
            key=apiKeyService.create(userId,"disconnect-"+i).plaintext();
            try (StreamingChat chat=ask(m)) { assertThat(chat.readWords(1)).isTrue(); }
        }
        await().until(() -> jdbc.queryForObject("select count(*) from requests where user_id=? and state='SUCCEEDED'",Integer.class,userId)==4);
        assertThat(a.requests()).isEqualTo(4);
        assertThat(b.requests()).isZero();
    }

    /** 最后一刻才走：字都给他了，用量也马上就到，上游的活干完了，按用量收。 */
    @Test
    void leavingAtTheVeryEndIsStillChargedByTheReportedUsage() throws Exception {
        a.speak(3, 200);                                                      // 第 3 个字以后 0.2 秒说"说完了"，再过 0.2 秒报用量
        StreamingChat chat = ask(model(FakeUpstream.OPENAI_STYLE_MODEL, OK_MODEL));
        chat.readWords(3);
        chat.close();

        finishedTicket();
        assertPaidByReport(3);
    }

    // ---------- 先记后发，边发边记 ----------

    @Test
    void theFirstWordIsOnRecordBeforeTheMemberGetsIt() throws Exception {
        a.speak(100, 20);
        try (StreamingChat chat = ask(model(OK_MODEL, OK_MODEL))) {
            chat.next();                                                      // 刚收到第一段
            RequestTicket t = onlyTicket();
            assertThat(t.getState()).isEqualTo("IN_FLIGHT");
            assertThat(t.getFirstContentAt()).isNotNull();
            assertThat(t.getEstPromptTokens()).isEqualTo(EST_PROMPT);
            assertThat(t.getIsStream()).isTrue();
            assertThat(attempts()).extracting(UpstreamAttempt::getState).containsExactly("PREPARED");
            assertThat(walletMapper.selectById(userId).getReserved()).isEqualByComparingTo(t.getHoldAmount());   // 钱还占着
        }
    }

    /** 先记，再发。把这张单锁住，网关就记不了：上游早就开口了，成员也什么都不能收到，连响应头都没有；锁一放，才收到。 */
    @Test
    void nothingIsSentBeforeItIsOnRecord() throws Exception {
        a.speak(5, 300);                                                      // 0.3 秒开口，在那之前把单子锁住
        String m = model(OK_MODEL, OK_MODEL);
        try (ExecutorService another = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<StreamingChat> asking = another.submit(() -> ask(m));
            await().pollInterval(Duration.ofMillis(10)).until(() -> a.requests() == 1);
            transaction.executeWithoutResult(t -> {
                jdbc.queryForMap("select state from requests where user_id = ? for update", userId);
                await().pollDelay(Duration.ofSeconds(1)).until(() -> true);
                assertThat(a.sent()).hasSizeGreaterThan(2);                   // 上游已经说了几个字
                assertThat(asking.isDone()).isFalse();
            });
            try (StreamingChat chat = asking.get()) {
                chat.readAll();
                assertWholeAnswer(chat, 5);
            }
        }
        assertPaidByReport(5);
    }

    /** 第一个字发出去，马上记一次，不用等下一段来：网关这时候死了，也知道给过字。 */
    @Test
    void theFirstWordIsCountedAtOnce() throws Exception {
        a.speak(2, 800);
        try (StreamingChat chat = ask(model(OK_MODEL, OK_MODEL))) {
            chat.readWords(1);
            await().atMost(Duration.ofMillis(500)).until(() -> deliveredOnRecord() == 1);   // 第二个字 0.8 秒以后才来
        }
    }

    @Test
    void progressIsWrittenDownWhileItIsSpeaking() throws Exception {
        a.speak(60, 20);                                                      // 说一秒多，每 0.1 秒记一次
        try (StreamingChat chat = ask(model(OK_MODEL, OK_MODEL))) {
            chat.readUntil(() -> deliveredOnRecord() > 0);                    // 收一段，查一次库
            int before = deliveredOnRecord();
            LocalDateTime checkpoint = onlyTicket().getLastCheckpointAt();
            chat.readUntil(() -> deliveredOnRecord() > before);

            assertThat(chat.finishReason()).as("说到一半就该看得到").isNull();
            RequestTicket t = onlyTicket();
            assertThat(t.getState()).isEqualTo("IN_FLIGHT");
            assertThat(t.getDeliveredTokens()).isBetween(before + 1, 60);
            assertThat(t.getLastCheckpointAt()).isAfter(checkpoint);
            chat.readAll();
        }
        assertPaidByReport(60);
    }

    // ---------- 结不了账 ----------

    /** 结账的时候数据库出错：单子停在 IN_FLIGHT，钱还占着，等恢复任务收尾。成员那边不能显示"说完了"。 */
    @Test
    void whenTheMoneyCannotBeSettledTheTicketWaitsForRecovery() throws Exception {
        a.speak(5, 100);
        try (StreamingChat chat = ask(model(OK_MODEL, OK_MODEL))) {
            chat.readWords(1);
            jdbc.update("insert into wallet_ledger (user_id, entry_type, amount, idem_key) values (?, 'GRANT', 0, ?)",
                    userId, "charge:" + onlyTicket().getRequestId());         // 占住那条流水的键，结账就插不进去
            chat.readAll();
            assertThat(chat.text()).isEqualTo(FakeUpstream.text(5));
            assertThat(chat.finishReason()).isNull();
            assertThat(chat.done()).isFalse();
            assertThat(chat.error()).as("pending settlement is not a terminal event").isNull();
        }
        RequestTicket t = onlyTicket();
        assertThat(t.getState()).isEqualTo("IN_FLIGHT");
        assertThat(t.getUsageSource()).isNull();
        assertThat(walletMapper.selectById(userId).getBalance()).isEqualByComparingTo(seed);
        assertThat(walletMapper.selectById(userId).getReserved()).isEqualByComparingTo(t.getHoldAmount());
        assertThat(attempts()).singleElement().satisfies(a -> {               // 上游报的用量记下来了，恢复的时候按它收
            assertThat(a.getState()).isEqualTo("COMPLETED");
            assertThat(a.getCompletionTokens()).isEqualTo(5);
        });
        String id = t.getRequestId();
        int cursor = jdbc.queryForObject("select max(last_seq) from stream_pages where request_id=? and terminal=0",
                Integer.class, id);
        jdbc.update("delete from wallet_ledger where user_id=? and idem_key=? and entry_type='GRANT'",userId,"charge:"+id);
        assertThat(recovery.finish(id).name()).isEqualTo("CHARGED");
        assertThat(recovery.finish(id).name()).isEqualTo("ALREADY_FINISHED");
        String tail = replay(id,cursor,200);
        assertThat(tail).startsWith("id: "+(cursor+1)+"\n").endsWith("data: [DONE]\n\n").doesNotContain("internal_error");
        assertThat(replay(id,0,200)).endsWith(tail);
        assertThat(jdbc.queryForObject("select count(*) from wallet_ledger where user_id=? and idem_key=? and entry_type='CHARGE'",
                Integer.class,userId,"charge:"+id)).isOne();
    }

    // ---------- 半路被别人收尾 ----------

    /** 恢复任务以为网关死了，按 3 个字收了钱。流发现单子已经不归自己，就得停下，不能再收一次。 */
    @Test
    void aTicketFinishedBySomeoneElseStopsTheStreamAndIsNotChargedTwice() throws Exception {
        a.speak(500, 20);
        try (StreamingChat chat = ask(model(OK_MODEL, OK_MODEL))) {
            chat.readWords(3);
            finishLikeARecoveryJob(onlyTicket(), 3);

            chat.readAll();                                                   // 流自己停了，没有说完 500 个字
            assertThat(chat.words()).isLessThan(100);
            assertThat(chat.done()).isFalse();
            assertThat(chat.error()).as("已有其他事务收尾，当前流不抢占终态序号").isNull();
        }
        assertThat(a.hungUpAfter()).as("上游应该看到连接断了").isNotNull();
        RequestTicket t = onlyTicket();
        assertThat(t.getStateReason()).isEqualTo("RECOVERED");                // 别人写的结论没有被改掉
        assertThat(t.getDeliveredTokens()).isEqualTo(3);
        assertMoney(price(EST_PROMPT, 3));
    }

    private void finishLikeARecoveryJob(RequestTicket t, int delivered) {
        BigDecimal charge = price(EST_PROMPT, delivered);
        int won = jdbc.update("""
                update requests set state = 'SUCCEEDED', state_reason = 'RECOVERED', usage_source = 'ESTIMATED', delivered_tokens = ?, finished_at = now(3)
                 where request_id = ? and state = 'IN_FLIGHT'""", delivered, t.getRequestId());
        assertThat(won).isEqualTo(1);
        jdbc.update("update user_wallets set balance = balance - ?, reserved = reserved - ? where user_id = ?", charge, t.getHoldAmount(), userId);
        jdbc.update("insert into wallet_ledger (user_id, entry_type, amount, idem_key) values (?, 'CHARGE', ?, ?)",
                userId, charge.negate(), "charge:" + t.getRequestId());
    }

    /** 还没开口，单子就被别人放掉了：不能再发给成员，回 409。 */
    @Test
    void aTicketFinishedBySomeoneElseBeforeTheFirstWordIs409() throws Exception {
        a.speak(5, 500);
        String m = model(OK_MODEL, OK_MODEL);
        try (ExecutorService another = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<StreamingChat> asking = another.submit(() -> ask(m));      // 要等它开口才有响应，所以放到另一根线程里问
            await().untilAsserted(() -> assertThat(onlyTicket().getState()).isEqualTo("IN_FLIGHT"));
            assertThat(settlementService.release(onlyTicket().getRequestId(), "RECOVERED")).isTrue();
            try (StreamingChat chat = asking.get()) {
                assertPlainJsonError(chat, 409);
            }
        }
        assertThat(a.hungUpAfter()).as("上游应该看到连接断了").isNotNull();
        assertThat(b.requests()).isZero();
        assertNotCharged("RECOVERED");
    }

    // ---------- 到上游的连接 ----------

    /** 说完了，连接留着给下一个请求用，不用每次重新连。走 HTTP/1.1：HTTP/2 会把所有请求挤在一条连接上，人一多，上游就不接了。 */
    @Test
    void theConnectionIsKeptForTheNextAnswer() throws Exception {
        a.speak(5, 30);                                                       // 说慢一点，网关每一段都跟得上
        String m = model(OK_MODEL, OK_MODEL);
        for (int i = 0; i < 5; i++) {
            try (StreamingChat chat = ask(m)) {
                chat.readAll();
                assertWholeAnswer(chat, 5);
            }
        }
        assertThat(a.requests()).isEqualTo(5);
        assertThat(a.connections()).isEqualTo(1);
        assertThat(a.askedForHttp2()).isFalse();
    }

    // ---------- 还没看清是谁，就别替他收东西（要真的端口，MockMvc 演不出来）----------

    /**
     * 只说要发多少，正文一个字都还没发，就得答复。Spring 自带的两样东西会抢在我们前面：把表单整个读进内存，把上传的文件存到硬盘上，
     * 连钥匙都没有的人也能让它这么干。我们只收 JSON，两样都关了。
     */
    @ParameterizedTest
    @CsvSource({
            "PATCH, application/json,                  2000000, 413",
            "PATCH, application/x-www-form-urlencoded, 2000000, 413",
            "POST,  multipart/form-data,               0,       401"})
    void nothingIsReadBeforeTheChecks(String method, String type, int length, int status) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(20_000);                                      // 等不到答复，就是它在等我们把正文发完。慢的机器上，头一个请求自己就要好几秒，别等得太短
            socket.getOutputStream().write((method + " /v1/chat/completions HTTP/1.1\r\nHost: localhost\r\nContent-Type: " + type
                    + "\r\nContent-Length: " + length + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            assertThat(new String(socket.getInputStream().readNBytes(12), StandardCharsets.UTF_8)).isEqualTo("HTTP/1.1 " + status);
        }
    }

    // ---------- 余额不够，限流 ----------

    @Test
    void notEnoughCreditIs402InJsonAndTheUpstreamIsNeverCalled() throws Exception {
        newMember("0.0001");
        try (StreamingChat chat = ask(model(OK_MODEL, OK_MODEL))) {
            assertThat(assertPlainJsonError(chat, 402).path("type").asString()).isEqualTo("insufficient_credit");
        }
        assertThat(a.requests() + b.requests()).isZero();
        assertThat(ticketMapper.selectCount(new LambdaQueryWrapper<RequestTicket>().eq(RequestTicket::getUserId, userId))).isZero();
        assertThat(walletMapper.selectById(userId).getBalance()).isEqualByComparingTo(seed);
        assertThat(walletMapper.selectById(userId).getReserved()).isEqualByComparingTo("0");
    }

    /** 这里一把 key 同时只能有 2 个没跑完的。 */
    @Test
    void aStreamKeepsItsPlaceUntilItEnds() throws Exception {
        String m = model(OK_MODEL, OK_MODEL);
        a.speak(40, 20);
        StreamingChat first = ask(m);                                         // 一秒左右说完
        a.speak(500, 20);
        StreamingChat second = ask(m);                                        // 一直说
        try (StreamingChat third = ask(m)) {
            assertThat(assertPlainJsonError(third, 429).path("code").asString()).isEqualTo("too_many_running");
        }
        first.readAll();
        await().atMost(Duration.ofSeconds(1)).until(() -> {                   // 说完了，位置马上空出来
            try (StreamingChat next = ask(m)) {
                return next.status() == 200;
            }
        });
        second.close();                                                       // 人走了，位置也要还
        String places = "tokenhub:running:{" + apiKeyService.findByPlaintext(key).getId() + "}";
        await().atMost(Duration.ofSeconds(5)).until(() -> redis.opsForZSet().zCard(places) == 0);
    }
}
