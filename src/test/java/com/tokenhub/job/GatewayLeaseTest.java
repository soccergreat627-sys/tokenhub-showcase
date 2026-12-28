package com.tokenhub.job;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class GatewayLeaseTest {
    @Test void lostLeaseCannotBeReused() {
        var lease = new GatewayLease(mock(JdbcTemplate.class),false,true,45);
        try {
            lease.start();
            assertThat(lease.active()).isTrue();
            assertThat(lease.owner()).hasSize(26);
            // No row was updated. The lease was not extended.
            lease.beat();
            assertThat(lease.active()).isFalse();
            lease.beat();
            assertThat(lease.active()).isFalse();
        } finally { lease.stop(); }
    }

    @Test void singleNodeDoesNotDependOnLeaseTable() {
        var lease = new GatewayLease(null,true,true,45);
        lease.start();
        assertThat(lease.owner()).isNull();
        assertThat(lease.active()).isTrue();
        lease.stop();
    }

    @Test void clockMarginIsRequired() {
        var lease = new GatewayLease(null,false,true,8);
        assertThatIllegalArgumentException().isThrownBy(lease::start);
        lease.stop();
    }
}
