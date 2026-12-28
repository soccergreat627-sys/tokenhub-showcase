package com.tokenhub.controller;

import com.tokenhub.entity.LlmModel;
import com.tokenhub.entity.Wallet;
import com.tokenhub.service.ApiKeyService;
import com.tokenhub.service.ModelCatalogService;
import com.tokenhub.service.ReconciliationService;
import com.tokenhub.service.ReconciliationService.Check;
import com.tokenhub.service.ReconciliationService.Report;
import com.tokenhub.service.UserService;
import com.tokenhub.service.WalletService;
import com.tokenhub.support.FakeUpstream;
import com.tokenhub.support.Races;
import com.tokenhub.support.StreamingChat;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 乱来一通，账还得对得上：1000 个请求，一半是流式，上游随机出各种毛病，有人余额很少，有人重复提交，有人听到一半就走，中途还在加额度。
 * 一边跑一边对账（不能误报），跑完再对一次，还要和测试自己另外算的那本账一样。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // All 100 concurrent workers must reach the wallet race. Admission shedding has its own overload test.
        properties = {"tokenhub.limits.key-per-minute=100000", "tokenhub.limits.key-running=100000",
                "tokenhub.limits.node-running=100000"})
@AutoConfigureMockMvc
class RandomWorkloadReconcileTest {

    private static final int REQUESTS = 1000;
    private static final int AT_ONCE = 100;
    private static final int MODELS = 100;
    /** 说完了，可是用量没报、报的不能用、没来得及报。 */
    private static final List<String> WITHOUT_USAGE = List.of(FakeUpstream.NO_USAGE_MODEL, FakeUpstream.NULL_USAGE_MODEL,
            FakeUpstream.ZERO_USAGE_MODEL, FakeUpstream.ZERO_OUTPUT_MODEL, FakeUpstream.CUT_BEFORE_USAGE_MODEL);
    private static final int WORDS = 12;                                      // 一个流式的回答说几个字
    private static final String REFUSED = "refused";                          // 端口没人听
    private static final List<String> BEHAVIOURS = List.of(
            FakeUpstream.OK_MODEL, FakeUpstream.OK_MODEL, FakeUpstream.OK_MODEL, FakeUpstream.OK_MODEL, FakeUpstream.OK_MODEL,
            FakeUpstream.OK_MODEL, FakeUpstream.OK_MODEL, FakeUpstream.OK_MODEL, FakeUpstream.OK_MODEL, FakeUpstream.OK_MODEL,
            FakeUpstream.FAIL_MODEL, FakeUpstream.REJECT_MODEL, FakeUpstream.BUSY_MODEL, FakeUpstream.BAD_KEY_MODEL, FakeUpstream.HANG_MODEL,
            FakeUpstream.HTML_MODEL, FakeUpstream.NO_USAGE_MODEL, FakeUpstream.NULL_USAGE_MODEL, FakeUpstream.ZERO_USAGE_MODEL, FakeUpstream.ZERO_OUTPUT_MODEL, REFUSED,
            // 下面这些只有流式才出毛病，不是流式的请求碰到它们一切正常
            FakeUpstream.OPENAI_STYLE_MODEL, FakeUpstream.KEEP_ALIVE_MODEL, FakeUpstream.CUT_AFTER_USAGE_MODEL, FakeUpstream.CUT_BEFORE_USAGE_MODEL, FakeUpstream.THINKING_MODEL,
            FakeUpstream.RUNNING_USAGE_MODEL, FakeUpstream.RUNNING_USAGE_CUT_MODEL,
            FakeUpstream.CUT_MODEL, FakeUpstream.STALL_MODEL, FakeUpstream.ENDS_EARLY_MODEL, FakeUpstream.ERROR_PIECE_MODEL, FakeUpstream.NOT_JSON_MODEL,
            FakeUpstream.CUT_BEFORE_WORDS_MODEL, FakeUpstream.STALL_BEFORE_WORDS_MODEL);

    @LocalServerPort int port;
    @Autowired MockMvc mvc;
    @Autowired ModelCatalogService catalog;
    @Autowired UserService userService;
    @Autowired ApiKeyService apiKeyService;
    @Autowired WalletService walletService;
    @Autowired ReconciliationService reconciliation;
    @Autowired JdbcTemplate jdbc;

    private record Member(Long id, String key) {}

    /** 该收多少，测试自己拿价格算，不用被测代码的计算器。 */
    private record Model(String name, BigDecimal input, BigDecimal output) {
        BigDecimal price(int promptTokens, int completionTokens) {
            return input.multiply(BigDecimal.valueOf(promptTokens)).add(output.multiply(BigDecimal.valueOf(completionTokens))).movePointLeft(6);
        }
    }

    /** leaveAfter：流式的，听到第几个字就走；0 是一直听完。 */
    private record Plan(Member member, Model model, String idempotencyKey, boolean stream, int leaveAfter) {}

    /** 听到一半走掉的人，走的时候看到了几个字。 */
    private record Left(Plan plan, String requestId, int seen) {}

    @Test
    void theBooksBalanceWhateverHappens() throws Exception {
        long seed = System.nanoTime();
        Random random = new Random(seed);
        FakeUpstream upstream = new FakeUpstream();
        upstream.speak(WORDS, 5);
        FakeUpstream gone = new FakeUpstream();
        gone.close();

        List<Member> members = new ArrayList<>();
        Map<Long, BigDecimal> granted = new ConcurrentHashMap<>();
        for (int i = 0; i < 8; i++) {
            Long id = userService.create("rw_" + seed + "_" + i, null).getId();
            members.add(new Member(id, apiKeyService.create(id, "t").plaintext()));
            grant(id, i < 6 ? "10" : "0.02", "first", granted);               // 最后两个人的钱不够用到最后
        }
        List<Model> models = new ArrayList<>();
        for (int i = 0; i < MODELS; i++) {
            models.add(model(seed + "-" + i, random, upstream.baseUrl(), gone.baseUrl()));
        }
        List<Plan> plans = new ArrayList<>();
        for (int i = 0; i < REQUESTS; i++) {
            plans.add(new Plan(members.get(random.nextInt(members.size())), models.get(random.nextInt(MODELS)),
                    random.nextInt(10) == 0 ? "again-" + random.nextInt(10) : null,         // 十分之一带幂等键，故意撞
                    random.nextBoolean(),                                                  // 一半是流式
                    random.nextInt(4) == 0 ? random.nextInt(1, 9) : 0));                   // 流式的，四分之一听到一半就走
        }

        Map<Integer, Integer> statuses = new ConcurrentSkipListMap<>();
        Map<Integer, Integer> streamStatuses = new ConcurrentSkipListMap<>();
        Map<Long, BigDecimal> spent = new ConcurrentHashMap<>();
        List<Left> left = new CopyOnWriteArrayList<>();
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicInteger audits = new AtomicInteger();
        List<Throwable> alarms = new CopyOnWriteArrayList<>();
        Thread auditor = Thread.ofVirtual().uncaughtExceptionHandler((t, e) -> alarms.add(e)).start(() -> {
            while (running.get()) {
                members.forEach(m -> assertClean(m, audits));
            }
        });

        Semaphore slots = new Semaphore(AT_ONCE);
        Races.run(REQUESTS, i -> {
            slots.acquire();
            try {
                Plan plan = plans.get(i);
                if (plan.stream()) {
                    streamStatuses.merge(listen(plan, spent, left), 1, Integer::sum);
                } else {
                    int status = mvc.perform(chat(plan)).andReturn().getResponse().getStatus();
                    statuses.merge(status, 1, Integer::sum);
                    if (status == 200) {
                        spent.merge(plan.member().id(), plan.model().price(FakeUpstream.PROMPT_TOKENS, FakeUpstream.COMPLETION_TOKENS), BigDecimal::add);
                    }
                }
                if (i % 50 == 0) {
                    grant(plan.member().id(), "0.001", "g" + i, granted);     // 有人在用，管理员同时在加额度
                }
                return true;
            } finally {
                slots.release();
            }
        });
        await().atMost(Duration.ofSeconds(10)).until(() -> members.stream().allMatch(m -> unfinished(m) == 0));   // 人走了，网关收尾还要一点时间
        running.set(false);
        auditor.join();

        assertThat(alarms).as("边跑边对账，一次都不该报错，seed " + seed).isEmpty();
        assertThat(left).isNotEmpty();
        left.forEach(l -> spent.merge(l.plan().member().id(), owedBy(l), BigDecimal::add));
        BigDecimal total = BigDecimal.ZERO;
        for (Member m : members) {
            assertClean(m, audits);
            Wallet wallet = walletService.get(m.id());
            BigDecimal paid = spent.getOrDefault(m.id(), BigDecimal.ZERO);
            assertThat(wallet.getBalance()).isEqualByComparingTo(granted.get(m.id()).subtract(paid));   // 和测试自己记的账一样
            assertThat(wallet.getReserved()).isEqualByComparingTo("0");                                   // 没有一分钱还占着
            total = total.add(paid);
        }

        // 会不会漏记：上游真的收到过多少次请求，账上就得有多少条调用记录。没连上的、发送之前已超时的，上游都没收到。
        int recorded = 0, unknown = 0;
        for (Member m : members) {
            Map<String, Object> calls = jdbc.queryForMap("""
                    select count(*) recorded, coalesce(sum(a.state = 'UNKNOWN'), 0) unknown
                      from upstream_attempts a join requests r on r.request_id = a.request_id
                     where r.user_id = ? and coalesce(a.error_type, '') not in ('UNREACHABLE','LOCAL_TIMEOUT')""", m.id());
            recorded += ((Number) calls.get("recorded")).intValue();
            unknown += ((Number) calls.get("unknown")).intValue();
        }
        assertThat(recorded).as("attempts sent, seed " + seed).isEqualTo(upstream.requests());
        upstream.close();

        System.out.printf("%n%d 个请求的结果：%s，流式的 %s，其中 %d 个人听到一半走了%n上游收到 %d 次，账上记了 %d 次，其中 %d 次说不清上游收没收钱%n一共对了 %d 次账，次次都对得上；8 个成员一共花了 %s%n%n",
                REQUESTS, new TreeMap<>(statuses), new TreeMap<>(streamStatuses), left.size(), upstream.requests(), recorded, unknown, audits.get(), total.toPlainString());
    }

    /**
     * 问一次流式，把这个成员该付的钱记到测试自己的账上：他收到几个字就是几个输出 token。
     * 输入：上游报了用量，按它报的 9 算；完整但没报用量时只收保守估算的输出，异常断流免费。报没报，看是哪个上游模型答的就知道。
     */
    private int listen(Plan plan, Map<Long, BigDecimal> spent, List<Left> left) throws Exception {
        try (StreamingChat chat = StreamingChat.open("http://127.0.0.1:" + port + "/v1", plan.member().key(), plan.idempotencyKey(), body(plan, true))) {
            if (chat.status() != 200) {
                return chat.status();
            }
            if (plan.leaveAfter() > 0 && chat.readWords(plan.leaveAfter())) {
                left.add(new Left(plan, chat.header("X-Request-Id"), chat.words()));
                return 200;                                                   // 走人。他到底该付多少，等网关收完尾再看
            }
            chat.readAll();
            boolean reported = chat.done() && !WITHOUT_USAGE.contains(chat.answeredBy());
            assertThat(chat.done()).isEqualTo(chat.error() == null);          // 要么说完了，要么告诉他断了
            if (chat.done()) spent.merge(plan.member().id(), reported
                    ? plan.model().price(FakeUpstream.PROMPT_TOKENS, chat.words())
                    : estimate(plan, chat.words(), false), BigDecimal::add);
            return 200;
        }
    }

    /** 走掉的人该付多少：网关说发了几个字就是几个，但是不能比他看到的少，也不能比上游说过的多。 */
    private BigDecimal estimate(Plan plan, int delivered, boolean stopped) {
        int letters = FakeUpstream.text(delivered).length() - delivered;
        return plan.model().price(stopped ? 1 : 0, Math.min(delivered, Math.max(1, (70 * delivered + 22 * letters) / 100)));
    }

    private BigDecimal owedBy(Left l) {
        Map<String, Object> ticket = jdbc.queryForMap("select state, state_reason, usage_source, delivered_tokens from requests where request_id = ?", l.requestId());
        int delivered = ((Number) ticket.get("delivered_tokens")).intValue();
        if ("FAILED".equals(ticket.get("state"))) {
            assertThat((String) ticket.get("state_reason")).startsWith("UPSTREAM_");
            return BigDecimal.ZERO;
        }
        assertThat(ticket.get("state")).isEqualTo("SUCCEEDED");
        assertThat(delivered).isBetween(l.seen(), WORDS);
        boolean reported = ticket.get("usage_source").equals("REPORTED");     // 他走的时候，上游可能已经说完了
        return reported ? l.plan().model().price(FakeUpstream.PROMPT_TOKENS, delivered) : estimate(l.plan(), delivered, !"NO_USAGE".equals(ticket.get("state_reason")));
    }

    private int unfinished(Member m) {
        return jdbc.queryForObject("select count(*) from requests where user_id = ? and state in ('RESERVED', 'IN_FLIGHT')", Integer.class, m.id());
    }

    private void assertClean(Member m, AtomicInteger audits) {
        Report report = reconciliation.run(m.id());
        audits.incrementAndGet();
        assertThat(report.checks()).filteredOn(c -> c.level().equals("MUST")).allMatch(Check::ok);
        assertThat(report.ok()).isTrue();
    }

    private void grant(Long userId, String amount, String tag, Map<Long, BigDecimal> granted) {
        walletService.grant(userId, new BigDecimal(amount), tag + "-" + userId, null);
        granted.merge(userId, new BigDecimal(amount), BigDecimal::add);
    }

    /** 一个模型配 1 到 3 家上游，每家随机一种表现；价格也随机，最多 6 位小数。 */
    private Model model(String tag, Random random, String upstream, String gone) {
        LlmModel model = catalog.createModel("rw-" + tag, 1024);
        BigDecimal input = BigDecimal.valueOf(random.nextInt(1, 20_000_000), 6);
        BigDecimal output = BigDecimal.valueOf(random.nextInt(1, 80_000_000), 6);
        catalog.addPricing(model.getId(), input, output);
        int routes = random.nextInt(1, 4);
        for (int i = 0; i < routes; i++) {
            String behaviour = BEHAVIOURS.get(random.nextInt(BEHAVIOURS.size()));
            Long provider = catalog.createProvider("rw-" + tag + "-" + i, behaviour.equals(REFUSED) ? gone : upstream, null).getId();
            catalog.addRoute(model.getId(), provider, behaviour, (i + 1) * 10);
        }
        return new Model(model.getName(), input, output);
    }

    private MockHttpServletRequestBuilder chat(Plan plan) {
        MockHttpServletRequestBuilder request = post("/v1/chat/completions").header("Authorization", "Bearer " + plan.member().key())
                .contentType(MediaType.APPLICATION_JSON).content(body(plan, false));
        return plan.idempotencyKey() == null ? request : request.header("Idempotency-Key", plan.idempotencyKey());
    }

    private static String body(Plan plan, boolean stream) {
        return "{\"model\":\"" + plan.model().name() + "\",\"stream\":" + stream + ",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":64}";
    }
}
