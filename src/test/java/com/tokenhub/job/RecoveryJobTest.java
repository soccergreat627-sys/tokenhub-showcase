package com.tokenhub.job;

import com.tokenhub.billing.RecoveryService;
import com.tokenhub.billing.RecoveryService.Outcome;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.redis.RateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 恢复任务什么时候跑、挑哪些单。不用数据库：它要问的都是别人，假的就够了。 */
class RecoveryJobTest {

    private static final LocalDateTime BEFORE_THE_DOOR_OPENED = LocalDateTime.of(2026, 12, 23, 10, 0);

    private final RequestTicketMapper tickets = mock(RequestTicketMapper.class);
    private final RecoveryService recovery = mock(RecoveryService.class);
    private final RateLimiter limiter = mock(RateLimiter.class);

    private RecoveryJob job(boolean singleGateway) {
        when(tickets.now()).thenReturn(BEFORE_THE_DOOR_OPENED);
        RecoveryJob job = new RecoveryJob(tickets, recovery, limiter, singleGateway, 120, 600);
        job.lookAtTheClock();
        return job;
    }

    @Test
    void theClockIsReadOnceBeforeTheDoorOpens() {
        RecoveryJob job = job(true);
        when(tickets.now()).thenReturn(BEFORE_THE_DOOR_OPENED.plusSeconds(5));
        job.run(null);
        job.sweep();
        verify(tickets, org.mockito.Mockito.times(2)).dead(BEFORE_THE_DOOR_OPENED, 900);
    }

    @Test
    void oneThatFailsDoesNotHoldUpTheOthers() {
        when(tickets.dead(any(), anyLong())).thenReturn(List.of("A", "B", "C"));
        when(recovery.finish("B")).thenThrow(new IllegalStateException("wallet missing"));
        when(recovery.finish("C")).thenReturn(Outcome.CHARGED);
        job(true).sweep();
        verify(recovery).finish("A");
        verify(recovery).finish("C");
    }

    @Test
    void aDatabaseThatIsAwayDoesNotStopTheGatewayFromStarting() {
        when(tickets.dead(any(), anyLong())).thenThrow(new DataAccessResourceFailureException("away"));
        assertThatCode(() -> job(true).run(null)).doesNotThrowAnyException();
    }

    @Test
    void placesHeldByDeadRequestsAreGivenBackAtTheStart() {
        job(true).run(null);
        var order = inOrder(limiter, tickets);
        order.verify(limiter).forgetRunning();
        order.verify(tickets).dead(any(), anyLong());
    }

    @Test
    void withSeveralGatewaysOnlyTheAgeCounts() {
        job(false).run(null);
        verify(tickets).dead(isNull(), eq(900L));
        verify(limiter, never()).forgetRunning();
    }
}
