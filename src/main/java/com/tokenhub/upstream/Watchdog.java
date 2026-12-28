package com.tokenhub.upstream;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 看门狗：到点了还没人来撤，就动手关掉那条流。阻塞在 read 上的线程会立刻抛 IOException（12/18 技术验证过）。
 * 所有请求共用一根守护线程：它只负责"到点关流"，几微秒的活，不用一人一根。
 */
final class Watchdog {

    private static final ScheduledThreadPoolExecutor CLOCK = clock();

    private Watchdog() {
    }

    static ScheduledFuture<?> after(long nanos, Runnable cut) {
        return CLOCK.schedule(cut, nanos, TimeUnit.NANOSECONDS);
    }

    static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) {
        }
    }

    private static ScheduledThreadPoolExecutor clock() {
        ScheduledThreadPoolExecutor clock = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "upstream-watchdog");
            t.setDaemon(true);
            return t;
        });
        clock.setRemoveOnCancelPolicy(true);      // 撤掉的马上扔掉。流式每读一行就定一次、撤一次，不扔会越积越多
        return clock;
    }
}
