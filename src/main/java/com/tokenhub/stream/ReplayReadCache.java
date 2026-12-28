package com.tokenhub.stream;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Per-node fan-out for authenticated subscribers. Neither credentials nor decrypted events enter
 * this cache. Active snapshots are short-lived even if Kafka is down. The controller bounds the
 * number of concurrent loaders by its reader permits.
 */
final class ReplayReadCache {
    record Key(String rid, int after, long version) {}

    record Block(int first, int last, boolean terminal, byte[] ciphertext) {}

    record Snapshot(ReplayStore.Status status, List<Block> blocks) {
        long weight() {
            long bytes = 256;
            for (Block block : blocks) bytes += 96L + block.ciphertext().length;
            return bytes;
        }
    }

    private record Entry(Snapshot value, long expires, long weight) {}

    private static final long ACTIVE_NANOS = Duration.ofMillis(150).toNanos();
    private static final long COMPLETE_NANOS = Duration.ofSeconds(30).toNanos();
    private static final int SHARDS = 16;
    private final Shard[] shards = new Shard[SHARDS];
    private final ConcurrentHashMap<Key, CompletableFuture<Snapshot>> loading =
            new ConcurrentHashMap<>();
    private final LongSupplier clock;
    private final long budgetPerShard;

    ReplayReadCache() {
        this(System::nanoTime, 1024 * 1024);
    }

    ReplayReadCache(LongSupplier clock, long budgetPerShard) {
        this.clock = clock;
        this.budgetPerShard = budgetPerShard;
        for (int i = 0; i < SHARDS; i++) shards[i] = new Shard();
    }

    void prune() {
        long now = clock.getAsLong();
        for (Shard shard : shards) shard.prune(now);
    }

    Snapshot get(Key key, Supplier<Snapshot> loader) throws InterruptedException {
        Shard shard = shards[key.hashCode() & (SHARDS - 1)];
        Snapshot hit = shard.get(key);
        if (hit != null) return hit;
        var future = new CompletableFuture<Snapshot>();
        var other = loading.putIfAbsent(key, future);
        if (other != null) {
            try {
                return other.get();
            } catch (ExecutionException failure) {
                if (failure.getCause() instanceof RuntimeException error) throw error;
                throw new IllegalStateException("Replay load failed", failure.getCause());
            }
        }
        try {
            // A prior load can complete between the initial lookup and putIfAbsent.
            Snapshot snapshot = shard.get(key);
            if (snapshot == null) {
                snapshot = loader.get();
                shard.put(key, snapshot);
            }
            future.complete(snapshot);
            return snapshot;
        } catch (RuntimeException | Error failure) {
            future.completeExceptionally(failure);
            throw failure;
        } finally {
            loading.remove(key, future);
        }
    }

    private final class Shard {
        private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
        private long weight;

        synchronized Snapshot get(Key key) {
            Entry entry = entries.get(key);
            if (entry == null) return null;
            if (clock.getAsLong() - entry.expires() < 0) return entry.value();
            entries.remove(key);
            weight -= entry.weight();
            return null;
        }

        synchronized void put(Key key, Snapshot snapshot) {
            long bytes = snapshot.weight();
            if (bytes > budgetPerShard) return;
            long ttl = snapshot.status().complete() ? COMPLETE_NANOS : ACTIVE_NANOS;
            Entry previous = entries.put(key, new Entry(snapshot, clock.getAsLong() + ttl, bytes));
            weight += bytes - (previous == null ? 0 : previous.weight());
            while (weight > budgetPerShard) weight -= entries.pollFirstEntry().getValue().weight();
        }

        synchronized void prune(long now) {
            entries.values()
                    .removeIf(
                            entry -> {
                                if (now - entry.expires() < 0) return false;
                                weight -= entry.weight();
                                return true;
                            });
        }
    }
}
