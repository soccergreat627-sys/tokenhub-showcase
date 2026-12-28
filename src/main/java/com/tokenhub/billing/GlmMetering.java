package com.tokenhub.billing;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
final class GlmMetering implements ProviderMeteringStrategy {
    static final String FLASH_X = "glm-4-flashx-250414";

    @Override
    public boolean supports(String upstreamModel) {
        return FLASH_X.equals(upstreamModel);
    }

    @Override
    public int captureLimit() {
        return GlmTokenizer.MAX_CHARS;
    }

    @Override
    public boolean allowsMinuteTotal() {
        return true;
    }

    @Override
    public Units estimate(JsonNode messages, String captured, int billable, int inputLimit) {
        if (captured != null
                && !captured.isEmpty()
                && GlmTokenizer.supports(messages, captured.length())) {
            var tokens = GlmTokenizer.estimate(messages, captured);
            if (tokens.input() <= inputLimit && tokens.output() > 0) {
                return new Units(tokens.input(), tokens.output(), true);
            }
        }
        return ProviderMeteringStrategy.super.estimate(messages, captured, billable, inputLimit);
    }
}
