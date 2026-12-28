package com.tokenhub.job;

import com.tokenhub.common.Ulid;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** One non-reusable ID per JVM. All lease comparisons use MySQL time. */
@Slf4j
@Component
public class GatewayLease {
    private final String id=Ulid.next();
    private final JdbcTemplate db;
    private final boolean clustered;
    private final int seconds;
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon(true).name("gateway-heartbeat").factory());
    private final AtomicBoolean fenced=new AtomicBoolean();
    private volatile long lastSuccess;

    public GatewayLease(JdbcTemplate db,@Value("${tokenhub.recovery.single-gateway}") boolean single,
                        @Value("${tokenhub.jobs:true}") boolean jobs,
                        @Value("${tokenhub.recovery.lease-seconds:45}") int seconds) {
        this.db=db;
        this.clustered=jobs && !single;
        this.seconds=seconds;
    }

    @PostConstruct
    void start() {
        if(!clustered) return;
        if(seconds<9) throw new IllegalArgumentException("lease must be at least 9s");
        lastSuccess=System.nanoTime();
        db.update("insert into gateway_instances values(?,now(3)+interval ? second)",id,seconds);
        timer.scheduleWithFixedDelay(this::beat,seconds/3,seconds/3,TimeUnit.SECONDS);
    }

    void beat() {
        if(fenced.get()) return;
        try {
            long start=System.nanoTime();
            int changed=db.update("""
                update gateway_instances set expires_at=now(3)+interval ? second
                where instance_id=? and expires_at>now(3)
                """,seconds,id);
            if(changed==1) lastSuccess=start;
            else if(fenced.compareAndSet(false,true)) log.error("Lease expired. Restart gateway {}",id);
        } catch(RuntimeException e) {
            log.warn("Lease renewal failed for {}",id,e);
        }
    }

    public boolean active() {
        return !clustered || (!fenced.get() &&
            System.nanoTime()-lastSuccess<TimeUnit.SECONDS.toNanos(seconds-2));
    }

    public String owner() { return clustered?id:null; }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
    }
}
