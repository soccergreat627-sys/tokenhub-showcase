package com.tokenhub.stream;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

/** 加速跨节点停止。消息可丢，本节点活跃订单的数据库轮询始终保留。 */
@Slf4j
@Component
@ConditionalOnProperty(name = "tokenhub.recovery.single-gateway", havingValue = "false")
class StreamStopHints {
    private final StringRedisTemplate redis;
    private final StreamStops stops;
    private final MeterRegistry metrics;
    private final String channel;
    private final ExecutorService workers;
    private RedisMessageListenerContainer listener;
    private boolean closed;

    StreamStopHints(StringRedisTemplate redis, StreamStops stops, MeterRegistry metrics,
                    @Value("${spring.data.redis.database:0}") int index) {
        this.redis = redis;
        this.stops = stops;
        this.metrics = metrics;
        // Redis Pub/Sub crosses database numbers, so scope the channel explicitly.
        channel = "tokenhub:stream:stop:v1:" + index;
        workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(256),
                Thread.ofPlatform().daemon(true).name("stop-hint-", 0).factory(),
                (task, pool) -> metrics.counter("tokenhub.stream.stop.hint.errors", "stage", "queue").increment());
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void publish(StreamStops.RemoteStop event) {
        try {
            redis.convertAndSend(channel, event.requestId());
        } catch (RuntimeException unavailable) {
            failed("publish", unavailable);
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    @Scheduled(initialDelay = 15000, fixedDelay = 15000)
    public synchronized void subscribe() {
        if (closed || listener != null) return;
        var container = new RedisMessageListenerContainer();
        try {
            container.setConnectionFactory(redis.getConnectionFactory());
            container.setTaskExecutor(workers);
            container.setSubscriptionExecutor(task -> Thread.ofVirtual().name("stop-subscribe").start(task));
            container.addMessageListener((message, pattern) -> {
                byte[] bytes = message.getBody();
                if (bytes.length == 26) stops.hinted(new String(bytes, StandardCharsets.US_ASCII));
            }, new ChannelTopic(channel));
            container.setErrorHandler(error -> failed("receive", error));
            container.afterPropertiesSet();
            container.start();
            listener = container;
        } catch (Exception unavailable) {
            failed("subscribe", unavailable);
            destroy(container);
        }
    }

    private void failed(String stage, Throwable error) {
        metrics.counter("tokenhub.stream.stop.hint.errors", "stage", stage).increment();
        log.warn("Stop notification {} failed ({}), database polling remains active",
                stage, error.getClass().getSimpleName());
    }

    @PreDestroy
    synchronized void close() {
        closed = true;
        if (listener != null) destroy(listener);
        workers.shutdownNow();
    }

    private void destroy(RedisMessageListenerContainer container) {
        try {
            container.destroy();
        } catch (Exception failure) {
            failed("shutdown", failure);
        }
    }
}
