package com.tokenhub.stream;

import com.tokenhub.billing.TokenEstimator;

/** Only after a successful page commit, count the entire retrievable answer once.
 * Writers are serialized by MemberStream; the producer also reads for checkpoints. */
final class DeliveryWindow {
    record Count(int delivered, int billable) {}

    private final TokenEstimator.Output output = new TokenEstimator.Output();
    private volatile Count latest = new Count(0, 0);

    // Count BPE over the complete UTF-8 text, not chunk-by-chunk. Never persist a second copy.
    private StringBuilder captured;
    private int captureLimit;

    void captureUpTo(int limit) {
        if (limit <= 0) return;
        captureLimit = limit;
        captured = new StringBuilder();
    }

    String captured() {
        return captured == null ? null : captured.toString();
    }

    void sent(String text) {
        if (text.isEmpty()) return;
        if (captured != null) {
            if (text.length() > captureLimit - captured.length()) captured = null;
            else captured.append(text);
        }
        int delivered = latest.delivered() + TokenEstimator.piece(text);
        output.add(text);
        latest = new Count(delivered, output.billable(delivered));
    }

    Count latest() {
        return latest;
    }
}
