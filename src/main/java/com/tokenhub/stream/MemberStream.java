package com.tokenhub.stream;

import com.tokenhub.upstream.UpstreamStream.Piece;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;
import com.tokenhub.billing.TokenEstimator;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * One producer, one optional initial viewer. An encrypted commit precedes publication.
 * A slow initial viewer can always come back by cursor. No socket write runs on the producer.
 */
final class MemberStream {
    private final String rid;
    private final ReplayStore store;
    private final boolean showUsage;
    private final ArrayBlockingQueue<String> queue = new ArrayBlockingQueue<>(128);
    private final List<String> tail = new ArrayList<>();
    private final List<String> batch = new ArrayList<>();
    private final List<String> texts = new ArrayList<>();
    private final DeliveryWindow delivery;
    private int batchChars;
    private int epoch;
    private RuntimeException failure;
    private int remaining = ReplayStore.MAX_BYTES;
    private int next = 1;
    private boolean staging;
    private volatile boolean detached;
    private static final String EOF = "";

    // Preserve first-token latency and the early stop window. Once a stream is
    // long-lived, permit larger encrypted commits instead of writing every 65 ms.
    static final int LONG_STREAM_START = 65;
    static int flushMillis(int next) { return next < LONG_STREAM_START ? 65 : 125; }
    static boolean fullPage(int next, int events, int chars) {
        int limit = next < LONG_STREAM_START ? 32 : 64;
        return events >= limit || chars >= limit * 1024;
    }

    MemberStream(ReplayStore store, String requestId, boolean showUsage, DeliveryWindow delivery) {
        this.delivery=delivery;
        this.store=store;
        this.rid=requestId;
        this.showUsage=showUsage;
    }

    void display(HttpServletResponse response) throws InterruptedException, IOException {
        int seq = 0;
        try {
            ReplayController.headers(response, rid);
            for (;;) {
                String part=queue.take();
                if (part.isEmpty()) return;
                ReplayController.frame(response,++seq,part);
            }
        } finally {
            detached=true;
        }
    }

    private void publish(String data) {
        if (!detached && !queue.offer(data)) {
            detached=true;
            queue.clear();
            queue.offer(EOF);
        }
    }

    void close() { publish(EOF); }

    /** There can be several leading metadata events, followed by exactly one first word. */
    void start(int prompt, List<Piece> prefix) {
        for (Piece piece : prefix) {
            String data = serialize(piece);
            if (data == null) continue;
            batch.add(data);
            texts.add(piece.text());
        }
        remaining -= store.start(rid, prompt, pendingDelivered(), batch);
        committed();
    }

    private int pendingDelivered() {
        int count = delivery.latest().delivered();
        for (String text : texts) if (!text.isEmpty()) count += TokenEstimator.piece(text);
        return count;
    }

    private void committed() {
        for (String text : texts) delivery.sent(text);
        next += batch.size();
        // Stamp the committed text before a local or cross-node reader can wake and stop.
        if (!batch.isEmpty()) store.published(rid);
        batch.forEach(this::publish);
        batch.clear();
        texts.clear();
        batchChars = 0;
    }

    private String serialize(Piece piece) {
        ObjectNode json = piece.json();
        if (!showUsage) {
            json.remove("usage");
            if (json.path("choices").isEmpty()) return null;
        }
        return json.toString();
    }

    synchronized void send(Piece piece) {
        if (failure!=null) throw failure;
        String data = serialize(piece);
        if (data == null) return;
        if (staging) {
            tail.add(data);
        } else {
            batch.add(data);
            texts.add(piece.text());
            batchChars+=data.length();
            // Initial metadata is read ahead by the provider adapter. Commit it with the
            // first text immediately. Bound later batches by time, number and size.
            if ((next == 1 && !piece.text().isEmpty()) || fullPage(next, batch.size(), batchChars)) {
                flushPage();
            } else if (batch.size()==1) {
                int expected=++epoch;
                CompletableFuture.delayedExecutor(flushMillis(next), TimeUnit.MILLISECONDS, Thread::startVirtualThread)
                        .execute(() -> timer(expected));
            }
        }
    }

    private synchronized void timer(int expected) {
        if (epoch!=expected) return;
        try { flushPage(); }
        catch (RuntimeException failed) { failure=failed; }
    }

    synchronized void flushPage() {
        if (failure!=null) throw failure;
        if (batch.isEmpty()) return;
        epoch++;
        try {
            remaining-=store.append(rid,next,false,batch,remaining);
            committed();
        } catch (RuntimeException error) {
            failure=error;
            throw error;
        } finally {
            batch.clear();
            texts.clear();
            batchChars=0;
        }
    }

    /** 同一帧既有正文又有 finish_reason。先写正文，只有写成功才能计费，结束标记和用量留到结账后。 */
    void sendFinalText(Piece piece, List<Piece> tail) {
        // 首帧即结束时，预读队列中可能还有角色等前导帧，保持先后顺序。
        for (Piece prefix : tail) send(prefix);
        tail.clear();
        ObjectNode text = piece.json().deepCopy();
        text.remove("usage");
        ((ObjectNode) text.path("choices").path(0)).putNull("finish_reason");
        send(new Piece(text, piece.text()));
        ((ObjectNode) piece.json().path("choices").path(0)).putObject("delta");
        tail.add(new Piece(piece.json(), ""));
    }

    /** The timer must not race the final claim or publish rolled-back data. */
    synchronized void stage(List<Piece> finalPieces, IntPredicate claim) {
        if (failure != null) throw failure;
        epoch++;
        staging = true;
        for (Piece piece : finalPieces) send(piece);
        tail.add("[DONE]");
        int delivered = pendingDelivered();
        store.seal(rid, next, batch, tail, remaining, () -> claim.test(delivered));
        committed();
    }

    void finish() { tail.forEach(this::publish); }
    void fail(String error) {
        // A lost JDBC acknowledgement may hide a committed page. Do not reuse its first
        // event id for an error. EOF makes the reader ask MySQL for the actual suffix.
        if (failure != null && !(failure instanceof ReplayStore.Closed)
                && !(failure instanceof org.springframework.dao.DataIntegrityViolationException)) return;
        publish(error);
    }
}
