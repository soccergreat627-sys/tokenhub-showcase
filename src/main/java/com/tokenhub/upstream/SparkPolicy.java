package com.tokenhub.upstream;

import com.tokenhub.common.BizException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ObjectNode;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** 只限制当前网关实例发往星火 X2.6 官方接口的请求。 */
@Component
final class SparkPolicy {
    private final boolean textOnly;
    private final Semaphore slots;

    SparkPolicy(@Value("${tokenhub.upstream.spark-text-only:false}") boolean textOnly,
                @Value("${tokenhub.upstream.spark-slots:0}") int capacity) {
        this.textOnly = textOnly;
        if (capacity < 0) throw new IllegalArgumentException("spark-slots must be nonnegative");
        slots = capacity == 0 ? null : new Semaphore(capacity, true);
    }

    private static boolean matches(String url, ObjectNode body) {
        return "https://maas-api.cn-huabei-1.xf-yun.com/v2".equals(url)
                && "spark-x2.6".equals(body.path("model").asString(""));
    }

    ObjectNode outgoing(String url, ObjectNode body) {
        if (!textOnly || !matches(url, body)) return body;
        ObjectNode copy = body.deepCopy();
        copy.putObject("thinking").put("type", "disabled");
        return copy;
    }

    // 排队期间还没有采购记录，也不持有数据库锁。
    Slot acquire(String url, ObjectNode body, long deadline, BooleanSupplier stopped) {
        if (slots == null || !matches(url, body)) return null;
        long now = System.nanoTime();
        long until = now + Math.min(deadline - now, TimeUnit.SECONDS.toNanos(20));
        boolean acquired = false;
        try {
            while (true) {
                if (stopped.getAsBoolean()) throw BizException.conflict("CLIENT_STOP", "stopped in upstream queue");
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                long left = until - System.nanoTime();
                if (left <= 0) throw new UpstreamException(UpstreamException.Kind.LOCAL_TIMEOUT, "Spark queue timed out", null);
                if (acquired) return new Slot(slots);
                acquired = slots.tryAcquire(Math.min(left, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS);
            }
        } catch (InterruptedException e) {
            if (acquired) slots.release();
            Thread.currentThread().interrupt();
            throw new UpstreamException(UpstreamException.Kind.BROKEN, "interrupted in Spark queue", e);
        } catch (RuntimeException e) {
            if (acquired) slots.release();
            throw e;
        }
    }

    static final class Slot implements AutoCloseable {
        private Semaphore owner;

        private Slot(Semaphore owner) { this.owner = owner; }

        void transferTo(UpstreamStream stream) {
            stream.onClose(owner::release);
            owner = null;
        }

        @Override public void close() {
            if (owner != null) owner.release();
            owner = null;
        }
    }
}
