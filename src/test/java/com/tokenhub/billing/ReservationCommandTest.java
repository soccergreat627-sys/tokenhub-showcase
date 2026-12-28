package com.tokenhub.billing;

import com.tokenhub.job.GatewayLease;
import com.tokenhub.mapper.RequestTicketMapper;
import com.tokenhub.mapper.WalletMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ReservationCommandTest {
    @Test
    void preservesStopAndSlotReferencesWithoutWebRequest() {
        var tickets = mock(RequestTicketMapper.class);
        var wallets = mock(WalletMapper.class);
        var lease = mock(GatewayLease.class);
        when(lease.active()).thenReturn(true);
        when(wallets.reserve(1L, BigDecimal.ONE)).thenReturn(1);
        var service = new ReservationService(tickets, wallets, lease);
        var ticket = service.reserve(new ReserveCommand(1L, 2L, "idem", BigDecimal.ONE,
                3L, 4L, 8, 128, true, "stop", "slot"));
        assertThat(ticket.getStopRef()).isEqualTo("stop");
        assertThat(ticket.getSlotId()).isEqualTo("slot");
        verify(tickets).insert(ticket);
    }
}
