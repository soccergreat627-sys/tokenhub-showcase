package com.tokenhub.stream;

import com.tokenhub.common.Ulid;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StreamStopHintsTest {
    private final String id = Ulid.next();
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AtomicInteger closed = new AtomicInteger();
    private final StreamStops owner = new StreamStops(db, e -> {}, meters);

    @Test
    void hintsNeedLocalOwnershipAndCommittedStopAndAreIdempotent() {
        owner.hinted(id);
        verifyNoInteractions(db);
        owner.begin(id);
        owner.attach(id, closed::incrementAndGet);
        when(db.queryForObject(contains("CLIENT_STOP"), eq(Integer.class), eq(id))).thenReturn(0, 1);
        owner.hinted(id);
        assertThat(owner.stopped(id)).isFalse();
        owner.hinted(id);
        owner.hinted(id);
        when(db.queryForList(contains("CLIENT_STOP"), eq(String.class))).thenReturn(List.of(id));
        owner.remoteStops();
        assertThat(closed.get()).isOne();
        assertThat(meters.get("tokenhub.stream.stop.interrupted").tag("via","redis").counter().count()).isEqualTo(1);
        assertThat(meters.find("tokenhub.stream.stop.interrupted").tag("via","poll").counter()).isNull();
    }

    @Test
    void failedPublishDoesNotUndoStopAndPollCanInterruptBeforeAttachment() {
        StreamStopHints hints = new StreamStopHints(redis, owner, meters, 14);
        try {
            StreamStops peer = new StreamStops(db, e -> hints.publish((StreamStops.RemoteStop)e), meters);
            owner.begin(id);
            when(db.update(contains("stop_at"), eq(id), eq(3L))).thenReturn(1, 0);
            when(redis.convertAndSend("tokenhub:stream:stop:v1:14", id)).thenThrow(new IllegalStateException());
            assertThat(peer.request(id, 3L)).isTrue();
            assertThat(peer.request(id, 3L)).isFalse();
            assertThat(owner.stopped(id)).isFalse();
            assertThat(meters.get("tokenhub.stream.stop.hint.errors").tag("stage", "publish").counter().count()).isEqualTo(1);
            when(db.queryForList(contains("CLIENT_STOP"), eq(String.class))).thenReturn(List.of(id));
            owner.remoteStops();
            owner.attach(id, closed::incrementAndGet);
            assertThat(closed.get()).isOne();
            assertThat(meters.get("tokenhub.stream.stop.interrupted").tag("via","poll").counter().count()).isEqualTo(1);
            verify(redis).convertAndSend("tokenhub:stream:stop:v1:14", id);
        } finally {
            hints.close();
        }
    }

    @Test
    void failedSweepRetriesAndOnlyReadsOurGateway() {
        var lease = mock(com.tokenhub.job.GatewayLease.class);
        when(lease.owner()).thenReturn("node-A");
        owner.configureWatcher(lease, 500);
        owner.shutdown();  // drive ticks deterministically
        owner.watch();
        verifyNoInteractions(db);
        owner.begin(id);
        owner.attach(id, closed::incrementAndGet);
        when(db.queryForList(contains("instance_id=?"), eq(String.class), eq("node-A")))
                .thenThrow(new IllegalStateException("temporary outage"))
                .thenReturn(List.of(id));
        owner.watch();
        assertThat(closed.get()).isZero();
        owner.watch();
        assertThat(closed.get()).isOne();
        assertThat(meters.get("tokenhub.stream.stop.sweep.errors").counter().count()).isOne();
        assertThat(meters.get("tokenhub.stream.stop.sweep").timer().count()).isEqualTo(2);
    }

    @Test
    void noHintOnLocalStopOrRejectedUpdate() {
        StreamStops local = new StreamStops(db, e -> {throw new AssertionError("unexpected publication");}, meters);
        local.begin(id);
        local.attach(id, closed::incrementAndGet);
        when(db.update(contains("stop_at"), eq(id), eq(3L))).thenReturn(1);
        assertThat(local.request(Ulid.next(), 3L)).isFalse();
        assertThat(local.request(id.toLowerCase(Locale.ROOT), 3L)).isTrue();
        assertThat(local.request("bad", 3L)).isFalse();
        assertThat(closed.get()).isOne();
        assertThat(meters.get("tokenhub.stream.stop.interrupted").tag("via","local").counter().count()).isEqualTo(1);
    }
}
