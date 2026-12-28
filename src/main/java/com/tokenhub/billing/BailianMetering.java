package com.tokenhub.billing;

import java.math.BigDecimal;
import java.net.http.HttpHeaders;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public final class BailianMetering implements ProviderMeteringStrategy {
    private static final Pattern AUDIT_UUID =
            Pattern.compile("(?i)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private final BigDecimal cachePrice;

    public BailianMetering(
            @Value("${tokenhub.settlement.bailian-cache-per-million:}") String cache) {
        cachePrice = cache.isBlank() ? null : new BigDecimal(cache);
        if (cachePrice != null
                && (cachePrice.signum() < 0
                        || cachePrice.scale() > 6
                        || cachePrice.compareTo(BigDecimal.TEN.pow(12)) >= 0)) {
            throw new IllegalArgumentException("invalid cache price");
        }
    }

    static boolean isQwen(String model) {
        return model != null && model.startsWith("qwen");
    }

    @Override
    public boolean supports(String upstreamModel) {
        return isQwen(upstreamModel);
    }

    // DashScope indexes the HTTP request UUID. The SSE id can have a prefix or be absent.
    @Override
    public Optional<String> auditRequestId(HttpHeaders headers) {
        var ids = headers.allValues("x-request-id");
        return ids.size() == 1 && AUDIT_UUID.matcher(ids.getFirst()).matches()
                ? Optional.of(ids.getFirst())
                : Optional.empty();
    }

    @Override
    public BigDecimal cachedInputPrice() {
        return cachePrice;
    }
}
