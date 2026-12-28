package com.tokenhub.support;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

/**
 * 并发测试的小工具：让 n 个虚拟线程同时起跑，返回"返回 true"的个数。
 * 线程里抛出的任何没预料到的异常会在 get() 里冒出来，让测试失败，而不是被吞掉。
 */
public final class Races {

    @FunctionalInterface
    public interface Attempt {
        boolean run(int index) throws Exception;
    }

    private Races() {}

    public static int run(int threads, Attempt attempt) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger ok = new AtomicInteger();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = IntStream.range(0, threads)
                    .mapToObj(i -> pool.submit(() -> {
                        start.await();                       // 都到齐了再一起冲
                        if (attempt.run(i)) ok.incrementAndGet();
                        return null;
                    }))
                    .toList();
            start.countDown();
            for (var f : futures) f.get(60, TimeUnit.SECONDS);
        }
        return ok.get();
    }
}
