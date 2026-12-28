package com.tokenhub.billing;

import java.util.List;
import org.springframework.stereotype.Component;

/** Spring orders plug-ins by @Order. Unknown models use bounded text accounting only. */
@Component
public final class ProviderMetering {
    private static final ProviderMeteringStrategy DEFAULT = model -> true;
    private final List<ProviderMeteringStrategy> strategies;

    public ProviderMetering(List<ProviderMeteringStrategy> strategies) {
        this.strategies = List.copyOf(strategies);
    }

    public ProviderMeteringStrategy forModel(String upstreamModel) {
        if (upstreamModel != null) {
            for (var strategy : strategies) {
                if (strategy.supports(upstreamModel)) return strategy;
            }
        }
        return DEFAULT;
    }
}
