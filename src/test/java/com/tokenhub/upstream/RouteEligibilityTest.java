package com.tokenhub.upstream;

import com.tokenhub.common.BizException;
import com.tokenhub.entity.UpstreamProvider;
import com.tokenhub.redis.ProviderCooldown;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

class RouteEligibilityTest {
    private static RouteSelector.Selected route(long id) {
        var provider = new UpstreamProvider();
        provider.setId(id);
        return new RouteSelector.Selected(null, provider);
    }

    @Test
    void noFallbackToAnExplicitlyBusyProvider() {
        var waiting = new ProviderCooldown.Snapshot(Set.of(1L), Set.of(1L));
        assertThatExceptionOfType(BizException.class)
                .isThrownBy(() -> RouteSelector.eligible(List.of(route(1)), waiting))
                .satisfies(e -> assertThat(e.getCode()).isEqualTo("NO_ROUTE"));
    }

    @Test
    void fallbackOnlyProbesTheFirstSoftFailure() {
        var waiting = new ProviderCooldown.Snapshot(Set.of(1L, 2L, 3L), Set.of(1L));
        var soft = route(2);
        assertThat(RouteSelector.eligible(List.of(route(1), soft, route(3)), waiting)).containsExactly(soft);
    }

    @Test
    void healthyRoutesKeepPriorityAndCandidateLimit() {
        var waiting = new ProviderCooldown.Snapshot(Set.of(1L, 2L), Set.of(1L));
        var routes = List.of(route(1), route(2), route(3), route(4), route(5), route(6));
        assertThat(RouteSelector.eligible(routes, waiting)).isEqualTo(routes.subList(2, 5));
    }
}
