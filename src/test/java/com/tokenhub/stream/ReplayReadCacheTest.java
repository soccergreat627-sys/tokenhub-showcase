package com.tokenhub.stream;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReplayReadCacheTest {
    private final AtomicLong now = new AtomicLong();
    private final ReplayReadCache cache = new ReplayReadCache(now::get, 512);
    private final ReplayReadCache.Key key = new ReplayReadCache.Key("rid", 7, 11);
    private final AtomicInteger loads = new AtomicInteger();
    private final Supplier<ReplayReadCache.Snapshot> load = () -> {
        loads.incrementAndGet();
        return new ReplayReadCache.Snapshot(new ReplayStore.Status("rid", "IN_FLIGHT", null),
                List.of(new ReplayReadCache.Block(8, 9, false, new byte[64])));
    };

    @Test
    void concurrentReadersShareOneEncryptedSnapshotLoad() throws Exception {
        var ready = new CountDownLatch(32);
        var results = new ArrayList<Future<ReplayReadCache.Snapshot>>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 32; i++) {
                results.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                    return cache.get(key, load);
                }));
            }
            var first = results.getFirst().get(5, TimeUnit.SECONDS);
            for (var entry : results) assertThat(entry.get(5, TimeUnit.SECONDS)).isSameAs(first);
        }
        assertThat(loads.get()).isOne();
    }

    @Test
    void newHintsBypassStaleDataAndMissedHintsExpireBeforeThePollingInterval() throws Exception {
        cache.get(key, load);
        cache.get(new ReplayReadCache.Key("rid", 7, 12), load);
        cache.get(new ReplayReadCache.Key("rid", 8, 11), load);
        cache.get(new ReplayReadCache.Key("other", 7, 11), load);
        assertThat(loads.get()).isEqualTo(4);
        now.addAndGet(Duration.ofMillis(151).toNanos());
        cache.get(key, load);
        assertThat(loads.get()).isEqualTo(5);
    }

    @Test
    void failedReadsAreRetriedAndOverBudgetBatchesAreNotRetained() throws Exception {
        assertThatThrownBy(() -> cache.get(key, () -> { throw new IllegalStateException("offline"); }))
                .isInstanceOf(IllegalStateException.class);
        cache.get(key, load);
        cache.get(key, load);
        assertThat(loads.get()).isOne();
        var tiny = new ReplayReadCache(now::get, 128);
        tiny.get(key, load);
        tiny.get(key, load);
        assertThat(loads.get()).isEqualTo(3);
        var sameShard = new ReplayReadCache.Key("rid", 7, 27);
        cache.get(sameShard, load);
        cache.get(key, load);
        assertThat(loads.get()).isEqualTo(5);
    }

    @Test
    void longStreamsIncreaseTheBatchButKeepTimeAndSizeBounds() {
        assertThat(MemberStream.flushMillis(2)).isEqualTo(65);
        assertThat(MemberStream.fullPage(2, 32, 32)).isTrue();
        assertThat(MemberStream.flushMillis(65)).isEqualTo(125);
        assertThat(MemberStream.fullPage(65, 32, 32)).isFalse();
        assertThat(MemberStream.fullPage(65, 64, 64)).isTrue();
        assertThat(MemberStream.fullPage(65, 1, 65536)).isTrue();
    }
}
