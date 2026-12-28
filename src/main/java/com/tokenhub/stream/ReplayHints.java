package com.tokenhub.stream;

import com.tokenhub.job.GatewayLease;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** 只唤醒等待中的读者。数据和游标都在 MySQL，通知可重复、乱序或丢失。 */
@Slf4j
@Component
public class ReplayHints {
    private static final int LIMIT = 4096;
    private static final Pattern REQUEST_ID = Pattern.compile("[0-9A-Z]{26}");
    private record Watch(long version, CountDownLatch changed) {}
    private final LinkedHashMap<String, Watch> watches = new LinkedHashMap<>(16, 0.75f, true);
    private long version;

    private final Set<String> pending = new LinkedHashSet<>();
    private final String broker, topic, group;
    private final Counter dropped, sent, received;
    private final ExecutorService workers = Executors.newFixedThreadPool(2,
            Thread.ofPlatform().daemon(true).name("replay-hints-", 0).factory());
    private volatile boolean closed;

    ReplayHints(GatewayLease lease, MeterRegistry meters,
                @Value("${tokenhub.packs.broker:localhost:9092}") String broker,
                @Value("${tokenhub.packs.topic:tokenhub.pack.v1}") String packsTopic,
                @Value("${tokenhub.stream.kafka-hints:true}") boolean enabled) {
        this.broker = broker;
        topic = packsTopic + ".stream-ready.v1";
        // Each gateway must get every hint. Single-gateway and jobs=false have no lease owner.
        String owner = lease.owner();
        group = enabled && owner != null && !broker.isBlank() ? topic + "." + owner : null;
        dropped = meters.counter("tokenhub.stream.replay.hints", "result", "dropped");
        sent = meters.counter("tokenhub.stream.replay.hints", "result", "sent");
        received = meters.counter("tokenhub.stream.replay.hints", "result", "received");
    }

    /** Capture before reading the database. An eviction causes an early reread, never a lost wakeup. */
    public long version(String rid) {
        synchronized (watches) {
            Watch watch = watches.get(rid);
            if (watch == null) {
                if (watches.size() >= LIMIT) watches.pollFirstEntry().getValue().changed.countDown();
                watch = new Watch(++version, new CountDownLatch(1));
                watches.put(rid, watch);
            }
            return watch.version;
        }
    }

    public void await(String rid, long observed, long timeoutMillis) throws InterruptedException {
        Watch watch;
        synchronized (watches) { watch = watches.get(rid); }
        if (watch != null && watch.version == observed) {
            watch.changed.await(timeoutMillis, TimeUnit.MILLISECONDS);
        }
    }

    private void wake(String rid) {
        Watch watch;
        synchronized (watches) { watch = watches.remove(rid); }
        if (watch != null) watch.changed.countDown();
    }

    /** Call only after committing a chunk or a terminal state. The writer never touches Kafka. */
    public void published(String rid) {
        wake(rid);
        if (group == null || closed || !REQUEST_ID.matcher(rid).matches()) return;
        synchronized (pending) {
            if (pending.size() < LIMIT) {
                if (pending.add(rid)) pending.notify();
            } else if (!pending.contains(rid)) dropped.increment();
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (group == null) return;
        workers.execute(() -> restart(this::publish));
        workers.execute(() -> restart(this::consume));
    }

    private void restart(Runnable loop) {
        while (!closed && !Thread.currentThread().isInterrupted()) {
            try {
                loop.run();
            } catch (RuntimeException failure) {
                if (closed) return;
                log.warn("Replay notifications unavailable ({}), database polling stays active",
                        failure.getClass().getSimpleName());
                try { Thread.sleep(3000); }
                catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
            }
        }
    }

    private void publish() {
        var producer = new KafkaProducer<String, String>(Map.of(
                "bootstrap.servers", broker, "max.block.ms", 500, "buffer.memory", 1048576L,
                "delivery.timeout.ms", 3000, "request.timeout.ms", 1500),
                new StringSerializer(), new StringSerializer());
        try {
            while (!closed) {
                synchronized (pending) {
                    while (pending.isEmpty() && !closed) pending.wait();
                }
                if (closed) return;
                Thread.sleep(25); // Coalesce bursts of chunks for the same request.
                flush(producer);
            }
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        } finally {
            producer.close(Duration.ZERO);
        }
    }

    void flush(Producer<String, String> producer) {
        List<String> batch;
        synchronized (pending) {
            batch = List.copyOf(pending);
            pending.clear();
        }
        // Even send() can block fetching metadata. Never hold the queue lock here.
        var failed = new AtomicBoolean();
        for (int i = 0; i < batch.size(); i++) {
            if (closed) return;
            if (failed.get()) {
                dropped.increment(batch.size() - i);
                return;
            }
            String rid = batch.get(i);
            try {
                producer.send(new ProducerRecord<>(topic, rid, rid), (metadata, failure) -> {
                    if (failure == null) sent.increment();
                    else {
                        failed.set(true);
                        dropped.increment();
                    }
                });
            } catch (RuntimeException unavailable) {
                // Don't pay the metadata timeout for every remaining item during an outage.
                dropped.increment(batch.size() - i);
                throw unavailable;
            }
        }
    }

    private void consume() {
        var consumer = new KafkaConsumer<String, String>(Map.of(
                "bootstrap.servers", broker, "group.id", group, "auto.offset.reset", "latest",
                "enable.auto.commit", false, "session.timeout.ms", 12000, "heartbeat.interval.ms", 3000),
                new StringDeserializer(), new StringDeserializer());
        try {
            consumer.subscribe(List.of(topic));
            while (!closed) {
                for (var record : consumer.poll(Duration.ofMillis(250))) receive(record);
            }
        } finally {
            consumer.close(Duration.ofSeconds(1));
        }
    }

    void receive(ConsumerRecord<String, String> record) {
        String rid = record.value();
        if (rid == null || !rid.equals(record.key()) || !REQUEST_ID.matcher(rid).matches()) return;
        received.increment();
        wake(rid); // Never publish a received hint back to Kafka.
    }

    @PreDestroy
    void close() throws InterruptedException {
        closed = true;
        synchronized (pending) { pending.notifyAll(); }
        workers.shutdown();
        if (!workers.awaitTermination(2, TimeUnit.SECONDS)) workers.shutdownNow();
    }
}
