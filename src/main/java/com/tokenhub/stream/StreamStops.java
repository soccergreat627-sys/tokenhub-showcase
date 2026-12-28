package com.tokenhub.stream;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import com.tokenhub.job.GatewayLease;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** One forwarding thread owns settlement. A stop request can arrive on another server. */
@Component
@RequiredArgsConstructor
public class StreamStops {
    private final JdbcTemplate db;
    private final ApplicationEventPublisher events;
    private final MeterRegistry metrics;

    record RemoteStop(String requestId) {}

    // The callback moves from cancelling the HTTP request to closing its response body.
    // A cancellation between those phases must also reach the new callback.
    private static final class Control {
        private volatile boolean stopped;
        private Runnable cancel;

        synchronized void attach(Runnable action) {
            cancel = action;
            if (stopped) action.run();
        }

        synchronized boolean stop() {
            if (stopped) return false;
            stopped = true;
            if (cancel != null) cancel.run();
            return true;
        }
    }

    private final Map<String, Control> active = new ConcurrentHashMap<>();

    public void begin(String rid) {
        active.put(rid, new Control());
    }

    public void attach(String rid, Runnable cancel) {
        Control control = active.get(rid);
        if (control != null) control.attach(cancel);
    }

    public boolean stopped(String rid) {
        Control control = active.get(rid);
        return control != null && control.stopped;
    }

    public void remove(String rid) {
        active.remove(rid);
    }

    /** 同一行上竞争结束权。只有先于停止请求取得结束权的流，才能使用尚未写出的结束帧结算。 */
    public boolean beginFinalization(String rid) {
        return db.update("""
            update requests set state_reason='FINALIZING'
             where request_id=? and is_stream=1 and state='IN_FLIGHT' and state_reason is null
            """, rid) == 1;
    }

    public boolean request(String rid, long userId) {
        // MySQL compares request IDs case-insensitively, the in-memory map does not.
        if (rid == null || !rid.matches("[0-9A-Za-z]{26}")) return false;
        rid = rid.toUpperCase(java.util.Locale.ROOT);
        int changed = db.update("""
            update requests set state_reason='STOPPING', stop_at=now(6)
             where request_id=? and user_id=? and is_stream=1 and state in ('RESERVED','IN_FLIGHT')
               and state_reason is null
            """, rid, userId);
        if (changed == 1) {
            Control local = active.get(rid);
            if (local != null) {
                interrupt(local, "local");
            } else {
                events.publishEvent(new RemoteStop(rid));
            }
        }
        return changed == 1;
    }

    /** accepted means that STOPPING won the race. Only the stream terminal event is final. */
    public Map<String,Object> requestStatus(String rid, long userId) {
        return request(rid,userId) ? Map.of("accepted",true,"phase","STOPPING") : Map.of("accepted",false);
    }

    public String byReference(String ref, long userId) {
        return db.queryForList("select request_id from requests where user_id=? and stop_ref=? and is_stream=1",
                String.class, userId, ref).stream().findFirst().orElse(null);
    }

    private void interrupt(Control control, String source) {
        if (control != null && control.stop())
            metrics.counter("tokenhub.stream.stop.interrupted", "via", source).increment();
    }

    // A hint by itself has no authority. Only the owning gateway queries MySQL.
    void hinted(String rid) {
        Control control = active.get(rid);
        if (control == null || control.stopped) return;
        Integer count = db.queryForObject("""
            select count(*) from requests where request_id=? and is_stream=1
              and state in ('RESERVED','IN_FLIGHT') and state_reason in ('STOPPING','CLIENT_STOP')
            """, Integer.class, rid);
        if (Integer.valueOf(1).equals(count)) interrupt(control, "redis");
    }

    private ScheduledExecutorService poller;
    private String owner;

    /** A single short read per active gateway, outside the shared reconciliation scheduler.
     * The owner index bounds reads to that gateway's in-flight work, even if history grows. */
    @Autowired
    void configureWatcher(GatewayLease lease,
                          @Value("${tokenhub.stream.stop-poll-millis:20}") int millis) {
        if (millis < 10 || millis > 500) throw new IllegalArgumentException("stop polling must be 10..500 ms");
        owner = lease.owner();
        poller = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon(true).name("stream-stop-watch").factory());
        // A single instance interrupts directly. Retain a slow sweep for legacy/unowned streams.
        int interval = owner == null ? 500 : millis;
        poller.scheduleWithFixedDelay(this::watch, interval, interval, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void shutdown() {
        if (poller != null) poller.shutdownNow();
    }

    void watch() {
        if (active.isEmpty()) return;
        try {
            metrics.timer("tokenhub.stream.stop.sweep").record(this::remoteStops);
        } catch (RuntimeException unavailable) {
            // Exceptions must not permanently cancel scheduleWithFixedDelay.
            metrics.counter("tokenhub.stream.stop.sweep.errors").increment();
        }
    }

    public void remoteStops() {
        if (active.isEmpty()) return;
        var ids = owner == null ? db.queryForList("""
            select request_id from requests where instance_id is null
              and state in ('RESERVED','IN_FLIGHT') and state_reason in ('STOPPING','CLIENT_STOP')
            """, String.class) : db.queryForList("""
            select request_id from requests force index (idx_requests_owner)
             where instance_id=? and state in ('RESERVED','IN_FLIGHT') and state_reason in ('STOPPING','CLIENT_STOP')
            """, String.class, owner);
        for (String rid : ids) interrupt(active.get(rid), "poll");
    }
}
