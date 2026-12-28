package com.tokenhub.stream;

import com.tokenhub.billing.CostCalculator;
import com.tokenhub.billing.SettlementService;
import com.tokenhub.entity.ModelPricing;
import com.tokenhub.entity.RequestTicket;
import com.tokenhub.entity.UpstreamAttempt;
import com.tokenhub.entity.UpstreamProvider;
import com.tokenhub.job.GatewayLease;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.redis.ProviderCooldown;
import com.tokenhub.upstream.AttemptRecorder;
import com.tokenhub.upstream.RouteSelector;
import com.tokenhub.upstream.UpstreamCaller;
import com.tokenhub.upstream.UpstreamException;
import com.tokenhub.upstream.UpstreamStream;
import com.tokenhub.upstream.UpstreamStream.Piece;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.*;

class StopDrainTest {
    private static final String RID = "01JM0000000000000000000014";
    private final JsonMapper json = JsonMapper.builder().build();
    private final ObjectNode body = json.createObjectNode();
    private final RequestTicket ticket = new RequestTicket();
    private final ModelPricing pricing = new ModelPricing();
    private final StreamStops stops = mock(StreamStops.class);
    private final UpstreamCaller caller = mock(UpstreamCaller.class);
    private final UpstreamStream stream = mock(UpstreamStream.class);
    private final UpstreamCaller.Opened call = new UpstreamCaller.Opened(stream,
            new RouteSelector.Selected(null, mock(UpstreamProvider.class)), new UpstreamAttempt());
    private final ReplayStore store = mock(ReplayStore.class);
    private final SettlementService settlement = mock(SettlementService.class);
    private final RequestTicketMapper requests = mock(RequestTicketMapper.class);
    private final GatewayLease lease = mock(GatewayLease.class);
    private final com.tokenhub.billing.StopSettlements deferred = mock(com.tokenhub.billing.StopSettlements.class);
    private final StreamRelay relay = new StreamRelay(stops, caller, mock(AttemptRecorder.class),
            mock(ProviderCooldown.class), requests, mock(CostCalculator.class), settlement, json, lease,
            store, mock(ReplayHints.class), 60_000, deferred, new com.tokenhub.billing.ProviderMetering(List.of()));
    private final Piece first = chunk("一"), second = chunk("二"), third = chunk("三");
    private final List<String> replay = new ArrayList<>();

    private Piece chunk(String text) {
        ObjectNode event = json.createObjectNode();
        event.putArray("choices").addObject().putObject("delta").put("content", text);
        return new Piece(event, text);
    }

    @BeforeEach
    void setup() {
        ticket.setRequestId(RID);
        ticket.setModelId(7L);
        body.putArray("messages").addObject().put("role", "user").put("content", "hi");
        when(lease.active()).thenReturn(true);
        when(caller.open(RID, 7L, body)).thenReturn(call);
        when(stream.takeInitialPage()).thenReturn(List.of(first));
        when(stream.next()).thenReturn(second, third, null);
        when(stream.readCancelled()).thenReturn(true);
        when(requests.stopRequested(RID)).thenReturn(true);
        when(deferred.stage(eq(call),anyInt(),eq(1),anyInt(),isNull())).thenReturn(true);
        // MemberStream reuses its batch. Copy at the commit boundary, not during verification.
        when(store.start(eq(RID), eq(4), eq(1), anyList())).thenAnswer(i -> {
            replay.addAll(i.<List<String>>getArgument(3));
            return 10;
        });
        when(store.append(eq(RID), anyInt(), eq(false), anyList(), anyInt())).thenAnswer(i -> {
            assertThat(i.<Integer>getArgument(1)).isEqualTo(replay.size() + 1);
            replay.addAll(i.<List<String>>getArgument(3));
            return 10;
        });
    }

    @Test
    void stopFlushesThePendingPageBeforeSettlement() throws Exception {
        pumpBeforeTimer();
        assertThat(replay).containsExactly(first.json().toString(), second.json().toString(), third.json().toString());
        var order = inOrder(store, deferred);
        order.verify(store).start(eq(RID), eq(4), eq(1), anyList());
        order.verify(store).published(RID);
        order.verify(store).append(eq(RID), eq(2), eq(false), anyList(), eq(ReplayStore.MAX_BYTES - 10));
        order.verify(store).published(RID);
        // Three one-character frames give three delivered tokens and two billable tokens.
        order.verify(deferred).stage(call, 3, 1, 2, null);
        verifyNoMoreInteractions(store, settlement, deferred);
    }

    @Test
    void rejectedPageCannotAdvanceTheMeterOrWakeReaders() throws Exception {
        doThrow(new ReplayStore.Closed()).when(store).append(eq(RID), anyInt(), eq(false), anyList(), anyInt());
        pumpBeforeTimer();
        assertThat(replay).containsExactly(first.json().toString());
        verify(store).published(RID);
        verify(store).append(eq(RID), eq(2), eq(false), anyList(), anyInt());
        verify(deferred).stage(call, 1, 1, 1, null);
        verifyNoMoreInteractions(settlement);
    }

    @Test
    void stopThatWinsTheFinalLockKeepsTheDataPageAndDiscardsTheNormalTerminal() throws Exception {
        when(stream.readCancelled()).thenReturn(false);
        when(stream.isWhole()).thenReturn(false, false, true);
        doThrow(new ReplayStore.Closed()).when(store)
                .seal(eq(RID), eq(2), anyList(), anyList(), anyInt(), any());
        pumpBeforeTimer();
        verify(store).seal(eq(RID), eq(2), anyList(), anyList(), anyInt(), any());
        assertThat(replay).containsExactly(first.json().toString(), second.json().toString(), third.json().toString());
        verify(deferred).stage(call, 3, 1, 2, null);
    }

    private void pumpBeforeTimer() throws Exception {
        var constructor = Class.forName(StreamRelay.class.getName() + "$Progress").getDeclaredConstructor();
        constructor.setAccessible(true);
        Object progress = constructor.newInstance();
        var delivery = (DeliveryWindow) ReflectionTestUtils.getField(progress, "delivery");
        var member = new MemberStream(store, RID, false, delivery);
        member.start(4, List.of(first));
        // The 65 ms timer needs this monitor. Only pump can commit the pending page here,
        // even if the test thread is suspended between the second and third frame.
        synchronized (member) {
            ReflectionTestUtils.invokeMethod(relay, "pump", RID, call, member, progress);
            Boolean settled = ReflectionTestUtils.invokeMethod(relay, "settle", ticket, pricing, call, 4, progress, body);
            assertThat(settled).isTrue();
        }
    }

    @AfterEach
    void shutdown() {
        relay.drainGenerators();
    }

    @Test
    void disconnectedViewerReturnsBeforeTheProducerReleasesAdmission() throws Exception {
        var reading = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var release = mock(Runnable.class);
        var response = mock(HttpServletResponse.class);
        doThrow(new IOException("detached")).when(response).getOutputStream();
        doAnswer(invocation -> {
            reading.countDown();
            resume.await(10, TimeUnit.SECONDS);
            return null;
        }).when(stream).next();

        try {
            assertTimeoutPreemptively(Duration.ofSeconds(3),
                    () -> relay.relay(ticket, pricing, body, false, response, release));
            assertThat(reading.await(2, TimeUnit.SECONDS)).isTrue();
            verify(response).getOutputStream();
            verifyNoInteractions(release);
            verify(stops, never()).remove(RID);
            verify(stream, never()).close();
        } finally {
            resume.countDown();
            relay.drainGenerators();
        }
        verify(stream).close();
        verify(stops).remove(RID);
        verify(release).run();
    }

    @Test
    void upstreamTimeoutReleasesReservationAndAdmission() {
        var release = mock(Runnable.class);
        when(stream.readCancelled()).thenReturn(false);
        doThrow(new UpstreamException(UpstreamException.Kind.TIMEOUT, "timeout", null)).when(stream).next();
        relay.relay(ticket, pricing, body, false, new MockHttpServletResponse(), release);
        verify(stream).close();
        verify(settlement).release(RID, "UPSTREAM_TIMEOUT", 1);
        verify(stops).remove(RID);
        verify(release).run();
    }

    @Test
    void rejectedGenerationClosesStreamAndReturnsAdmissionToCaller() {
        var release = mock(Runnable.class);
        relay.drainGenerators();
        assertThatThrownBy(() -> relay.relay(ticket, pricing, body, false, new MockHttpServletResponse(), release))
                .isInstanceOf(RejectedExecutionException.class);
        verify(stream).close();
        verify(stops).remove(RID);
        verify(release).run();
        verifyNoInteractions(settlement, deferred);
    }

    @Test
    void stopRacingWithAnAlreadyParsedFrameStillDeliversTheBufferedSuffixOnce() throws Exception {
        var stopping = new AtomicBoolean();
        when(stops.stopped(RID)).thenAnswer(i -> stopping.get());
        when(stream.next()).thenAnswer(i -> {
            stopping.set(true);
            return second;
        }).thenReturn(third).thenReturn(null);
        var response = new MockHttpServletResponse();
        var release = mock(Runnable.class);
        relay.relay(ticket, pricing, body, false, response, release);
        verify(release).run();
        verify(stops).remove(RID);

        assertThat(replay).containsExactly(first.json().toString(), second.json().toString(), third.json().toString());
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(
                "id: 1\ndata: " + replay.get(0) + "\n\n" +
                "id: 2\ndata: " + replay.get(1) + "\n\n" +
                "id: 3\ndata: " + replay.get(2) + "\n\n" +
                "id: 4\ndata: " + ReplayController.error(json, "CLIENT_STOP", RID) + "\n\n");
        verify(deferred).stage(call, 3, 1, 2, null);
        verifyNoMoreInteractions(settlement);
    }
}
