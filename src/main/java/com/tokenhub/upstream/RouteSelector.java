package com.tokenhub.upstream;

import com.tokenhub.common.BizException;
import com.tokenhub.entity.ModelRoute;
import com.tokenhub.entity.UpstreamProvider;
import com.tokenhub.redis.ProviderCooldown;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/** 一个模型能走哪几条路：按 priority 从小到大排好，最多 3 条，由 UpstreamCaller 挨个试。以后要做负载均衡，也只改这里。 */
@Component
@RequiredArgsConstructor
public class RouteSelector {

    private static final int MAX_CANDIDATES = 3;

    private final com.tokenhub.service.InvocationCatalog catalog;
    private final ProviderCooldown cooldown;
    private final ProcurementLimits limits;

    /** 选中的一条路和它背后的上游，两样一起交出去。 */
    public record Selected(ModelRoute route, UpstreamProvider provider) {}

    /**
     * 能试的上游，按优先级排好，最多 3 家。被禁用的不要，正在冷却的先绕开。
     * 全在冷却时，可从普通连续失败的渠道里探测一家。限流或明确要求等待的渠道不得探测。
     */
    public List<Selected> candidates(Long modelId) {
        return candidates(modelId, false);
    }

    public List<Selected> candidates(Long modelId, boolean streaming) {
        // Do not send a streaming request to a route known to keep generating after disconnect.
        List<Selected> usable=catalog.routes(modelId).stream()
                .filter(s -> !streaming || !"UNSUPPORTED".equals(s.provider().getCancellationMode()))
                .toList();
        if (usable.isEmpty()) {
            throw noRoute();
        }
        boolean allUnpriced = usable.stream().noneMatch(s -> s.route().getCostInputPerMillion() != null &&
                s.route().getCostOutputPerMillion() != null);
        usable = usable.stream().filter(s -> limits.eligible(s, streaming)).toList();
        if (usable.isEmpty())
            throw limits.refuse(allUnpriced ? "MISSING_SUPPLIER_QUOTE" : "UNVERIFIED_CANCELLATION");
        var window = cooldown.snapshot(usable.stream().map(s -> s.provider().getId()).toList());
        return eligible(usable, window);
    }

    static List<Selected> eligible(List<Selected> usable, ProviderCooldown.Snapshot window) {
        var rested = usable.stream().filter(s -> !window.cooling().contains(s.provider().getId())).limit(MAX_CANDIDATES).toList();
        if (!rested.isEmpty()) return rested;
        return usable.stream().filter(s -> !window.retryLater().contains(s.provider().getId()))
                .findFirst().map(List::of).orElseThrow(RouteSelector::noRoute);
    }

    private static BizException noRoute() {
        return BizException.serviceUnavailable("NO_ROUTE", "no available upstream for this model");
    }
}
