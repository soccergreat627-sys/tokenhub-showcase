package com.tokenhub.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tokenhub.billing.RecoveryService;
import com.tokenhub.billing.RecoveryService.Outcome;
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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.ResourceTransactionManager;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 网关死在哪一步，账都得平。
 * 一次请求从头到尾要写十几次库。让它在每一次的前面、后面各死一回，再跑恢复任务，然后对账。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Timeout(60)
class CrashTest {

    /** 死了。用 Error，是因为网关里的 catch (RuntimeException) 接不住它：真的死了，那些收尾的代码一行都不会跑。 */
    private static final class Died extends Error {
        Died(String where) {
            super(where);
        }
    }

    /** 数着处理请求的那个线程写了几次库，数到该死的那一次就死。死了以后，它再也碰不到数据库。 */
    private static final class Death {
        private static volatile boolean watching;
        private static volatile int at;                                       // 第几次的时候死，0 = 不死
        private static volatile boolean afterwards;                           // 写之前死，还是写完了才死
        private static volatile Thread victim;
        private static final List<String> steps = new ArrayList<>();

        static void plan(int step, boolean after) {
            steps.clear();
            victim = null;
            at = step;
            afterwards = after;
            watching = true;
        }

        static void over() {
            watching = false;
        }

        static boolean watches() {
            return watching && Thread.currentThread().isVirtual();            // 网关用虚拟线程处理请求，测试自己不是
        }

        static void before(String step) {
            if (victim == Thread.currentThread()) {
                throw new Died("already dead");
            }
            steps.add(step);
            dieIf(!afterwards);
        }

        static void after() {
            dieIf(afterwards);
        }

        private static void dieIf(boolean now) {
            if (now && steps.size() == at) {
                victim = Thread.currentThread();
                throw new Died(steps.getLast());
            }
        }
    }

    @TestConfiguration
    static class Watch {
        /** 请求路上写库只经过这几个：四个 mapper，还有提交事务。 */
        @Bean
        static BeanPostProcessor deathWatch() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    for (Class<?> type : List.of(RequestTicketMapper.class, UpstreamAttemptMapper.class, WalletMapper.class, LedgerMapper.class, ResourceTransactionManager.class)) {
                        if (type.isInstance(bean)) {
                            return watched(bean, type);
                        }
                    }
                    return bean;
                }
            };
        }

        private static Object watched(Object real, Class<?> type) {
            return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
                boolean transaction = type == ResourceTransactionManager.class;
                boolean counts = Death.watches() && (transaction ? method.getName().equals("commit") : method.getDeclaringClass() != Object.class);
                try {
                    if (counts) {
                        try {
                            Death.before(type.getSimpleName() + "." + method.getName());
                        } catch (Died died) {
                            if (transaction) {                                // 没提交就死了：连接断开，数据库自己会回滚
                                ((PlatformTransactionManager) real).rollback((TransactionStatus) args[0]);
                            }
                            throw died;
                        }
                    }
                    Object result = method.invoke(real, args);
                    if (counts) {
                        Death.after();
                    }
                    return result;
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
        }
    }

    @LocalServerPort int port;
    @Autowired RecoveryService recovery;
    @Autowired ReconciliationService reconciliation;
    @Autowired ModelCatalogService catalog;
    @Autowired UserService userService;
    @Autowired ApiKeyService apiKeyService;
    @Autowired WalletService walletService;
    @Autowired RequestTicketMapper ticketMapper;
    @Autowired UpstreamAttemptMapper attemptMapper;
    @Autowired WalletMapper walletMapper;

    private FakeUpstream upstream;
    private Long userId;
    private String key;

    @BeforeEach
    void start() throws Exception {
        upstream = new FakeUpstream();
    }

    @AfterEach
    void stop() {
        Death.over();
        upstream.close();
    }

    private void newMember() {
        userId = userService.create("cr_" + System.nanoTime(), null).getId();
        walletService.grant(userId, BigDecimal.ONE, "cr-" + userId, null);
        key = apiKeyService.create(userId, "t").plaintext();
    }

    private String model(String behaviour) {
        long tag = System.nanoTime();
        LlmModel model = catalog.createModel("cr-" + tag, 1024);
        catalog.addPricing(model.getId(), BigDecimal.ONE, BigDecimal.TWO);
        Long bad = catalog.createProvider("cr-a-" + tag, upstream.baseUrl(), null).getId();
        Long good = catalog.createProvider("cr-b-" + tag, upstream.baseUrl(), null).getId();
        catalog.addRoute(model.getId(), bad, FakeUpstream.FAIL_MODEL, 10, null, null);          // 第一家先坏一次，换家的那几步也走到
        catalog.addRoute(model.getId(), good, behaviour, 20, null, null);
        return model.getName();
    }

    /** 问一次，收到什么算什么。返回收到了几段字。 */
    private int ask(String model, boolean stream) throws Exception {
        try (StreamingChat chat = StreamingChat.open("http://127.0.0.1:" + port + "/v1", key, null,
                "{\"model\":\"" + model + "\",\"stream\":" + stream + ",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":100}")) {
            chat.readAll();
            return chat.words();
        } catch (IOException cutOff) {
            return -1;                                                        // 连响应头都没等到，或者读到一半断了
        }
    }

    private RequestTicket ticket() {
        List<RequestTicket> all = ticketMapper.selectList(new LambdaQueryWrapper<RequestTicket>().eq(RequestTicket::getUserId, userId));
        assertThat(all.size()).isLessThanOrEqualTo(1);
        return all.isEmpty() ? null : all.getFirst();
    }

    @ParameterizedTest
    @CsvSource({"ok, false", "ok, true", "stream-cut, true", "stream-one-piece, true"})
    void whereverItDiesTheBooksAreRight(String behaviour, boolean stream) throws Exception {
        newMember();
        String warmUp = model(behaviour);
        Death.plan(0, false);
        ask(warmUp, stream);                                                  // 先好好跑一遍，看一共写几次库
        await().atMost(Duration.ofSeconds(5)).until(() -> ticket().getFinishedAt() != null);
        List<String> steps = List.copyOf(Death.steps);
        System.out.println("STEPS " + behaviour + " " + stream + " " + steps);

        int recovered = 0;
        for (int step = 1; step <= steps.size(); step++) {
            for (boolean after : new boolean[]{false, true}) {
                newMember();
                String model = model(behaviour);
                Death.plan(step, after);
                ask(model, stream);
                await().atMost(Duration.ofSeconds(5)).until(() -> Death.victim != null);
                Death.over();
                String where = (after ? "after " : "before ") + steps.get(step - 1) + " (" + step + ")";

                RequestTicket left = ticket();
                Outcome outcome = left == null ? null : recovery.finish(left.getRequestId());
                RequestTicket t = ticket();
                Wallet w = walletMapper.selectById(userId);
                System.out.println("DIED " + where + ": " + (left == null ? "no ticket" : left.getState() + " delivered " + left.getDeliveredTokens() + " -> " + outcome + " " + t.getState() + " " + t.getUsageSource()) + ", paid " + BigDecimal.ONE.subtract(w.getBalance()).toPlainString());
                assertThat(w.getReserved()).as(where).isEqualByComparingTo("0");
                assertThat(reconciliation.run(userId).checks()).as(where).filteredOn(c -> !c.ok()).extracting(Check::code).isSubsetOf("PLATFORM_PAID");
                if (outcome == Outcome.RELEASED || outcome == Outcome.CHARGED) {
                    recovered++;
                    boolean gotWords = left.getDeliveredTokens() != null && left.getDeliveredTokens() > 0;
                    boolean reported = attemptMapper.selectCount(new LambdaQueryWrapper<UpstreamAttempt>().eq(UpstreamAttempt::getRequestId, t.getRequestId()).eq(UpstreamAttempt::getState, "COMPLETED")) > 0;
                    assertThat(outcome == Outcome.CHARGED).as(where).isEqualTo(gotWords && reported);
                    assertThat(t.getUsageSource()).as(where).isEqualTo(gotWords && reported ? "REPORTED" : null);
                }
            }
        }
        assertThat(recovered).as("真的有单子留给恢复任务收尾").isGreaterThan(steps.size());
    }
}
