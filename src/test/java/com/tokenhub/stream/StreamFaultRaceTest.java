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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class StreamFaultRaceTest {
    private static final String RID = "01JM0000000000000000000012";
    private final StreamStops stops = mock(StreamStops.class);
    private final AttemptRecorder recorder = mock(AttemptRecorder.class);
    private final SettlementService settlement = mock(SettlementService.class);
    private final RequestTicketMapper requests = mock(RequestTicketMapper.class);
    private final GatewayLease lease = mock(GatewayLease.class);
    private final MemberStream member = mock(MemberStream.class);
    private final UpstreamStream stream = mock(UpstreamStream.class);
    private final ModelPricing pricing = mock(ModelPricing.class);
    private final RequestTicket ticket = mock(RequestTicket.class);
    private final JsonMapper json = JsonMapper.builder().build();
    private final UpstreamCaller.Opened call = new UpstreamCaller.Opened(stream,
            new RouteSelector.Selected(null, mock(UpstreamProvider.class)), mock(UpstreamAttempt.class));
    private final com.tokenhub.billing.StopSettlements deferred = mock(com.tokenhub.billing.StopSettlements.class);
    private final StreamRelay relay = new StreamRelay(stops, mock(UpstreamCaller.class), recorder,
            mock(ProviderCooldown.class), requests, mock(CostCalculator.class), settlement, json, lease,
            mock(ReplayStore.class), mock(ReplayHints.class), 2000, deferred,
            new com.tokenhub.billing.ProviderMetering(java.util.List.of()));
    private Object progress;

    @BeforeEach
    void firstPageAlreadyCommitted() throws ReflectiveOperationException {
        var constructor = Class.forName(StreamRelay.class.getName() + "$Progress").getDeclaredConstructor();
        constructor.setAccessible(true);
        progress = constructor.newInstance();
        var delivery = (DeliveryWindow) ReflectionTestUtils.getField(progress, "delivery");
        delivery.sent("首段");
        when(ticket.getRequestId()).thenReturn(RID);
        when(lease.active()).thenReturn(true);
        // The STOP becomes visible only after next() and the read-cancellation check.
        doAnswer(invocation -> {
            when(requests.stopRequested(RID)).thenReturn(true);
            throw new ReplayStore.Closed();
        }).when(member).flushPage();
    }

    @Test
    void lateStopAtFlushMustNotChargeForAnUpstreamFault() {
        var fault = new UpstreamException(UpstreamException.Kind.BAD_RESPONSE, "malformed frame", null);
        when(stream.next()).thenThrow(fault);
        when(stream.readCancelled()).thenReturn(false);
        when(settlement.release(RID, "UPSTREAM_BAD_RESPONSE", 1)).thenReturn(true);

        pumpAndSettle();

        assertThat(ReflectionTestUtils.getField(progress, "fault")).isSameAs(fault);
        assertThat(ReflectionTestUtils.getField(progress, "trouble")).isEqualTo("UPSTREAM_BAD_RESPONSE");
        verify(recorder).failed(call.attempt(), fault);
        verify(settlement).release(RID, "UPSTREAM_BAD_RESPONSE", 1);
        verifyNoMoreInteractions(settlement);
    }

    @Test
    void genuineReadCancellationStillChargesForCommittedContent() {
        when(stream.next()).thenReturn(null);
        when(stream.readCancelled()).thenReturn(true);
        when(deferred.stage(eq(call),anyInt(),eq(1),anyInt(),isNull())).thenReturn(true);

        pumpAndSettle();

        assertThat(ReflectionTestUtils.getField(progress, "fault")).isNull();
        assertThat(ReflectionTestUtils.getField(progress, "trouble")).isEqualTo("CLIENT_STOP");
        verifyNoInteractions(recorder);
        verify(deferred).stage(call, 1, 1, 1, null);
        verifyNoMoreInteractions(settlement);
    }

    private void pumpAndSettle() {
        ReflectionTestUtils.invokeMethod(relay, "pump", RID, call, member, progress);
        var order = inOrder(stream, member);
        order.verify(stream).next();
        order.verify(stream).readCancelled();
        order.verify(member).flushPage();
        var body = json.createObjectNode();
        body.putArray("messages").addObject().put("role", "user").put("content", "hi");
        Boolean settled = ReflectionTestUtils.invokeMethod(relay, "settle", ticket, pricing, call, 4, progress, body);
        assertThat(settled).isTrue();
    }
}
