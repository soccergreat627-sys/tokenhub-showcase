package com.tokenhub.stream;

import com.tokenhub.common.Ulid;
import com.tokenhub.job.GatewayLease;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ReplayHintsTest {
    private final String rid = Ulid.next();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final MockProducer<String, String> kafka =
            new MockProducer<>(true, new StringSerializer(), new StringSerializer());

    private ReplayHints node(String owner, boolean enabled) {
        var lease = mock(GatewayLease.class);
        when(lease.owner()).thenReturn(owner);
        return new ReplayHints(lease, meters, "unused", "test.packs", enabled);
    }

    @Test
    void localWakesSurviveACommitBetweenReadAndWaitWithKafkaDisabled() throws Exception {
        for (var hints : new ReplayHints[]{node(null, true), node("A", false)}) {
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                hints.start();
                long read = hints.version(rid);
                hints.published(rid);
                long after = hints.version(rid);
                assertThat(after).isNotEqualTo(read);
                pool.submit(() -> { hints.await(rid, read, 30_000); return true; }).get(2, TimeUnit.SECONDS);
                hints.await(rid, after, 1);
                assertThat(hints.version(rid)).isEqualTo(after);
                hints.flush(kafka);
                assertThat(kafka.history()).isEmpty();
            } finally {
                hints.close();
            }
        }
    }

    @Test
    void onlyTheMatchingReadersWakeAndKafkaDoesNotEchoOrCarryAnswerText() throws Exception {
        var writer = node("A", true);
        var reader = node("B", true);
        String other = Ulid.next();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            long before = reader.version(rid);
            long unrelated = reader.version(other);
            var first = pool.submit(() -> { reader.await(rid, before, 30_000); return true; });
            var second = pool.submit(() -> { reader.await(rid, before, 30_000); return true; });
            reader.receive(new ConsumerRecord<>("test.packs.stream-ready.v1", 0, 0, other, rid));
            reader.receive(new ConsumerRecord<>("test.packs.stream-ready.v1", 0, 1, rid, null));
            assertThat(reader.version(rid)).isEqualTo(before);
            for (int i = 0; i < 100; i++) writer.published(rid);
            writer.published("invalid request");
            writer.flush(kafka);
            assertThat(kafka.history()).hasSize(1);
            var record = kafka.history().getFirst();
            assertThat(record.topic()).isEqualTo("test.packs.stream-ready.v1");
            assertThat(record.key()).isEqualTo(rid);
            assertThat(record.value()).isEqualTo(rid);
            reader.receive(new ConsumerRecord<>(record.topic(), 0, 2, record.key(), record.value()));
            first.get(2, TimeUnit.SECONDS);
            second.get(2, TimeUnit.SECONDS);
            assertThat(reader.version(rid)).isNotEqualTo(before);
            assertThat(reader.version(other)).isEqualTo(unrelated);
            reader.flush(kafka);
            assertThat(kafka.history()).hasSize(1);
        } finally {
            writer.close();
            reader.close();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void aBlockedBrokerCannotBlockANewCommit() throws Exception {
        var hints = node("A", true);
        Producer<String, String> blocked = mock(Producer.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(blocked.send(any(), any())).thenAnswer(invocation -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            invocation.getArgument(1, Callback.class).onCompletion(null, new IllegalStateException("offline"));
            return null;
        });
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            hints.published(rid);
            hints.published(Ulid.next());
            var sending = pool.submit(() -> hints.flush(blocked));
            try {
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                long before = hints.version(rid);
                pool.submit(() -> hints.published(rid)).get(2, TimeUnit.SECONDS);
                assertThat(hints.version(rid)).isNotEqualTo(before);
            } finally {
                release.countDown();
            }
            sending.get(2, TimeUnit.SECONDS);
            assertThat(meters.get("tokenhub.stream.replay.hints").tag("result", "dropped")
                    .counter().count()).isEqualTo(2);
            hints.flush(kafka);
            assertThat(kafka.history()).hasSize(1);
        } finally {
            hints.close();
        }
    }

    @Test
    void aBacklogEvictsOldWatchesAndDropsExcessHintsWithoutLosingLocalWakes() throws Exception {
        var hints = node("A", true);
        try {
            long stale = hints.version(rid);
            for (int i = 1000; i < 6000; i++) {
                String id = "0".repeat(22) + i;
                hints.version(id);
                hints.published(id);
                hints.version(id);
            }
            long fresh = hints.version(rid);
            assertThat(fresh).isNotEqualTo(stale);
            hints.published(rid);
            assertThat(hints.version(rid)).isNotEqualTo(fresh);
            hints.flush(kafka);
            assertThat(kafka.history()).hasSize(4096);
            assertThat(meters.get("tokenhub.stream.replay.hints").tag("result", "dropped")
                    .counter().count()).isEqualTo(905);
        } finally {
            hints.close();
        }
    }
}
