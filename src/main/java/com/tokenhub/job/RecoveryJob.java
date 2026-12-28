package com.tokenhub.job;

import com.tokenhub.billing.RecoveryService;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.redis.RateLimiter;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 恢复任务：网关死了，没跑完的单还占着成员的钱，这里把它们一张一张收尾。启动的时候跑一次，以后每 15 秒跑一次。
 * 只碰肯定已经死了的单：
 *   这个网关开门之前建的   那是上一次启动留下的，那个网关已经没了
 *   建了超过 15 分钟的     请求最多跑 10 分钟，活着的不可能这么久
 * 第一条只在"一共就一台网关"的时候成立。要开好几台，就关掉 single-gateway，另用数据库租约判断实例是否失效。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "tokenhub.jobs", matchIfMissing = true)          // 测试里关掉，不然它会去收别的测试正在跑的单
public class RecoveryJob implements ApplicationRunner {

    private final RequestTicketMapper ticketMapper;
    private final RecoveryService recovery;
    private final RateLimiter limiter;
    private final boolean singleGateway;
    private final long longestSeconds;
    private volatile boolean initialized;
    private LocalDateTime bornAt;

    public boolean ready() { return initialized; }

    public RecoveryJob(RequestTicketMapper ticketMapper, RecoveryService recovery, RateLimiter limiter,
                       @Value("${tokenhub.recovery.single-gateway}") boolean singleGateway,
                       @Value("${tokenhub.upstream.request-timeout-seconds}") long requestSeconds,
                       @Value("${tokenhub.stream.max-seconds}") long streamSeconds) {
        this.ticketMapper = ticketMapper;
        this.recovery = recovery;
        this.limiter = limiter;
        this.singleGateway = singleGateway;
        this.longestSeconds = Math.max(requestSeconds, streamSeconds) + 300;   // 再留 5 分钟：往成员那边写会卡，换一家也要时间
    }

    /** 还没开门，先记下数据库现在几点。等开了门再问就晚了，新请求已经进来了。 */
    @PostConstruct
    void lookAtTheClock() {
        bornAt = singleGateway ? ticketMapper.now() : null;
    }

    /** 开门以后才动手：端口抢到了，才说明上一个网关真的没了。要是手滑启动了两次，第二个走不到这里。 */
    @Override
    public void run(ApplicationArguments args) {
        if (singleGateway) {
            limiter.forgetRunning();
        }
        initialized=true;
        sweep();
    }

    @Scheduled(initialDelay = 15, fixedDelay = 15, timeUnit = TimeUnit.SECONDS)
    public synchronized void sweep() {
        try {
            for (String requestId : ticketMapper.dead(bornAt, longestSeconds)) {
                finish(requestId);
            }
            ticketMapper.closeOrphans(bornAt,longestSeconds);
        } catch (RuntimeException e) {
            log.error("could not look for dead requests, retrying on next sweep", e);
        }
    }

    /** 一张收不了，不能连累后面的。下一分钟再试。 */
    private void finish(String requestId) {
        try {
            var result = recovery.finish(requestId);
            var row=ticketMapper.selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.tokenhub.entity.RequestTicket>()
                    .eq(com.tokenhub.entity.RequestTicket::getRequestId,requestId));
            if (row!=null && row.getSlotId()!=null) limiter.leave(row.getApiKeyId(),row.getSlotId());
            log.warn("request {} recovered: {}",requestId,result);
        } catch (RuntimeException e) {
            log.error("request {} could not be recovered, retrying on next sweep", requestId, e);
        }
    }
}
