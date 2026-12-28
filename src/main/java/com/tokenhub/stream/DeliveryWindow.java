package com.tokenhub.stream;

import com.tokenhub.billing.TokenEstimator;
import com.tokenhub.billing.GlmTokenizer;

/** Only after a successful page commit, count the entire retrievable answer once.
 * Writers are serialized by MemberStream; the producer also reads for checkpoints. */
final class DeliveryWindow {
    record Count(int delivered, int billable) {}

    private final TokenEstimator.Output output = new TokenEstimator.Output();
    private volatile Count latest = new Count(0, 0);

    // Count BPE over the complete UTF-8 text, not chunk-by-chunk. Never persist a second copy.
    private StringBuilder glm;

    void captureGlm() { glm = new StringBuilder(); }
    String captured() { return glm == null ? null : glm.toString(); }

    void sent(String text) {
        if (text.isEmpty()) return;
        if (glm != null) {
            if (text.length() > GlmTokenizer.MAX_CHARS - glm.length()) glm = null;
            else glm.append(text);
        }
        int delivered = latest.delivered() + TokenEstimator.piece(text);
        output.add(text);
        latest = new Count(delivered, output.billable(delivered));
    }

    Count latest() {
        return latest;
    }
}
