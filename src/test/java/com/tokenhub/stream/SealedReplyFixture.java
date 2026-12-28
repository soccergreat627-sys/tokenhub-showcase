package com.tokenhub.stream;

import java.util.List;

/** Use the real authenticated storage format for crash-window tests. */
public final class SealedReplyFixture {
    private SealedReplyFixture() {}

    public static void save(ReplayStore store, String rid, boolean empty) {
        int next = 1;
        if (!empty) store.append(rid, next++, false, List.of("{\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}"), 4096);
        store.append(rid, next, true, List.of("[DONE]"), 4096);
    }
}
