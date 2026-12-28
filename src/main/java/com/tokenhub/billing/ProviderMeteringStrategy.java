package com.tokenhub.billing;

import java.math.BigDecimal;
import java.net.http.HttpHeaders;
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/**
 * One Spring bean per upstream model family. A gateway alias must never select the tokenizer or
 * discount. Only the winning attempt's upstream model is relevant.
 */
public interface ProviderMeteringStrategy {
    boolean supports(String upstreamModel);

    /** Zero keeps the relay from collecting a second copy of the answer. */
    default int captureLimit() {
        return 0;
    }

    record Units(int input, int output, boolean tokenized) {}

    /** Only committed text may be used in a fallback, never an unobserved suffix. */
    default Units estimate(JsonNode messages, String captured, int billable, int inputLimit) {
        return new Units(TokenEstimator.stoppedInput(messages, false), billable, false);
    }

    /** Only trust a response header when the provider documents it as an audit key. */
    default Optional<String> auditRequestId(HttpHeaders headers) {
        return Optional.empty();
    }

    /** Snapshot the contracted rate. No discount is applied without audited hit counts. */
    default BigDecimal cachedInputPrice() {
        return null;
    }

    default boolean allowsMinuteTotal() {
        return false;
    }
}
