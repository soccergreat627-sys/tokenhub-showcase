package com.tokenhub.upstream;

import com.tokenhub.upstream.UpstreamException.Kind;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 一个正在说话的上游。next() 一次给一段，说完了给 null，出了岔子抛 UpstreamException。
 * 一段就是一行 "data: {...}"。空行、冒号开头的心跳不是内容，跳过，但是也算"有动静"。
 */
public class UpstreamStream implements AutoCloseable {

    /** 上游发来的一段。text 是这一段里的字，没有就是空串。 */
    public record Piece(ObjectNode json, String text) {}

    private static final long TAIL_WAIT = Duration.ofSeconds(1).toNanos();
    static final int MAX_LINE_CHARS = 1_048_576;
    static final int MAX_BUFFERED_FRAMES = 64;
    private static final int MAX_BUFFERED_CHARS = 1_048_576;

    private final InputStream in;
    private final BufferedReader lines;
    private final String provider;
    private final long deadline;                              // 整个请求的总时限
    private final long idleNanos;                             // 多久没动静就掐断
    private final ObjectMapper mapper;

    private final Queue<Piece> waiting = new ArrayDeque<>();  // 开口之前读到的几段，还没交出去
    private volatile Kind cutBecause;                         // 被看门狗掐断的，是因为什么
    private volatile boolean interrupted;
    private final AtomicBoolean closed = new AtomicBoolean();
    private Runnable onClose;

    // 由调用线程在将流交给 StreamRelay 之前绑定。
    void onClose(Runnable action) { onClose = action; }
    private boolean readCancelled;

    public boolean readCancelled() { return readCancelled || (ended && interrupted && !invalid); }
    private boolean invalid;
    private boolean interruptedBeforeDelivery;
    private int bufferedFrames;
    private int bufferedChars;
    private boolean spoke;                                    // 说过话了，哪怕一个字
    private boolean lengthLimited;
    private boolean finished;                                 // 看到 finish_reason 了：话说完了
    private boolean ended;                                    // 看到 [DONE] 了
    private Usage usage;                                      // 上游报的用量，没报就是 null；报了好几次，用最后一次的
    private String responseId;
    private final boolean cumulative;
    private Usage interim;

    /** Supplier-side observation only. Neither a final receipt nor a customer billing basis. */
    public String partialUsageNote() {
        return interim == null ? null : "interim_usage prompt=" + interim.promptTokens()
                + " completion=" + interim.completionTokens();
    }

    /** A provider task id remains useful for reconciliation even when no final usage arrives. */
    String responseId() { return responseId; }

    // DashScope audit logs index the HTTP request UUID. The SSE id can have a prefix or be absent.
    void bailianRequestId(String id) {
        if (id.matches("(?i)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) responseId=id;
    }

    UpstreamStream(InputStream in, String provider, long deadline, long idleNanos, ObjectMapper mapper) {
        this(in, provider, deadline, idleNanos, mapper, false);
    }

    UpstreamStream(InputStream in, String provider, long deadline, long idleNanos, ObjectMapper mapper, boolean cumulative) {
        this.cumulative = cumulative;
        this.in = in;
        // At STOP, close the transport immediately. The Java decoders may already hold
        // complete lines. Let them drain, but never start another network read.
        var transport = new FilterInputStream(in) {
            @Override public int read() throws IOException {
                return interrupted ? -1 : super.read();
            }
            @Override public int read(byte[] buf, int off, int len) throws IOException {
                return interrupted ? -1 : super.read(buf, off, len);
            }
            @Override public int available() throws IOException {
                return interrupted ? 0 : super.available();
            }
        };
        this.lines = new BufferedReader(new InputStreamReader(transport, StandardCharsets.UTF_8.newDecoder()));
        this.provider = provider;
        this.deadline = deadline;
        this.idleNanos = idleNanos;
        this.mapper = mapper;
    }

    /** 等它开口：读到第一段有字的为止，或者一直读到说完。读到的先攒着，next() 会照样交出来。 */
    void waitForFirstWord() {
        Piece piece;
        while ((piece = read()) != null) {
            waiting.add(piece);
            // A valid empty completion has already incurred input cost. Transfer ownership
            // now so STOP or EOF before [DONE] cannot discard the receipt and trigger failover.
            if (!piece.text().isEmpty() || result() != null) {
                return;
            }
        }
        if (result() == null) {                               // 一个字没收到，只允许明确报告输出量为 0
            throw new UpstreamException(Kind.BAD_RESPONSE, provider + " finished without text or valid empty-answer usage", null);
        }
    }

    /** Drain only the already validated first word, never read the network under a DB lock.
     * Final/empty first frames still go through the finish-reason splitter. */
    public List<Piece> takeInitialPage() {
        if (isWhole() || waiting.isEmpty()) return List.of();
        List<Piece> prefix = List.copyOf(waiting);
        waiting.clear();
        return prefix;
    }

    public Piece next() {
        checkActive();
        return waiting.isEmpty() ? read() : waiting.poll();
    }

    /** 上游正常结束，但回答被长度上限截断。 */
    public boolean hitOutputLimit() {
        return isWhole() && lengthLimited;
    }

    /** 协议正常结束，不代表模型已经说完。 */
    public boolean isWhole() {
        return !interruptedBeforeDelivery && !invalid && (finished || ended);
    }

    /** 回答完整，用量也报了，才有结果；差一样都是 null。明明说了话，却报输出 0 个，也当没报。流式没有整篇正文，body 是 null。 */
    public UpstreamResult result() {
        return !interrupted && isWhole() ? reported() : null;
    }

    /** 采购侧已知的完整用量，即使正文还在预读队列中，也不能因用户停止而丢失。 */
    public UpstreamResult reported() {
        if (invalid || !(finished || ended) || usage == null || spoke != (usage.completionTokens() > 0)) {
            return null;
        }
        return new UpstreamResult(null, usage.promptTokens(), usage.completionTokens(), responseId);
    }

    /** 只关闭底层流，唤醒正在等上游的读取线程。由读取线程负责收尾。 */
    public void interruptRead() {
        if (interrupted) return;
        interrupted = true;
        Watchdog.closeQuietly(in);
    }

    /** 断开上游。提前断开可以通知上游停止，实际停算与计费由上游决定。说完了的，把 [DONE] 后面的空尾巴读掉，这条连接还能给下一个请求用。 */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        try {
            closeTransport();
        } finally {
            if (onClose != null) onClose.run();
        }
    }

    private void closeTransport() {
        if (ended) {
            ScheduledFuture<?> alarm = Watchdog.after(TAIL_WAIT, () -> Watchdog.closeQuietly(in));
            try {
                // 正常只剩一个空行。限制尾部读取，避免 [DONE] 后的无界行占用内存。
                char[] buffer = new char[1024];
                for (int i = 0; i < 8 && lines.read(buffer) != -1; i++) { }
            } catch (IOException e) {
                // 读不到就算了，下一个请求重新连
            } finally {
                alarm.cancel(false);
            }
        }
        Watchdog.closeQuietly(in);
    }

    private Piece read() {
        while (!ended) {
            String line;
            try {
                line = readLine();
            } catch (UpstreamException e) {
                if (e.getKind() == Kind.BAD_RESPONSE) invalid = true;
                throw e;
            }
            if (line == null) {
                if (interrupted) throw cancelled();
                throw new UpstreamException(Kind.BROKEN, provider + " stopped before [DONE]", null);
            }
            if (line.startsWith("event:") && line.substring(6).strip().equals("error")) {
                invalid = true;
                throw new UpstreamException(Kind.BROKEN, provider + " sent an error event", null);
            }
            if (!line.startsWith("data:")) {
                continue;
            }
            String data = line.substring("data:".length()).strip();
            if (data.equals("[DONE]")) {
                ended = true;
            } else {
                try {
                    Piece piece = parse(data);
                    if (piece != null) return piece;
                } catch (UpstreamException e) {
                    invalid = true;          // 明确错误覆盖先前的 finish_reason，不能再走正常结算。
                    throw e;
                }
            }
        }
        return null;
    }

    /** 读一行。每读一行都定一次闹钟：太久没动静，或者总时限到了，就把流关掉。 */
    private String readLine() {
        checkActive();
        long left = deadline - System.nanoTime();
        Kind because = idleNanos < left ? Kind.STALLED : Kind.TIMEOUT;           // 先到的是哪一个
        AtomicBoolean armed = new AtomicBoolean(true);
        ScheduledFuture<?> alarm = Watchdog.after(Math.min(idleNanos, left), () -> {
            if (!armed.compareAndSet(true, false)) return;
            cutBecause = because;
            Watchdog.closeQuietly(in);                                            // 只能关 in：关 lines 会等它的锁，而锁正被读的人拿着
        });
        try {
            String line = boundedLine();
            if (!armed.compareAndSet(true, false)) throw new UpstreamException(because, provider + " read timed out", null);
            checkActive();
            return line;
        } catch (java.nio.charset.CharacterCodingException e) {
            if (interrupted && e instanceof java.nio.charset.MalformedInputException) throw cancelled();
            throw new UpstreamException(Kind.BAD_RESPONSE, provider + " sent invalid UTF-8", e);
        } catch (IOException e) {
            if (cutBecause == null) {
                if (interrupted) throw cancelled();
                throw new UpstreamException(Kind.BROKEN, "connection to " + provider + " broke in the middle of the answer", e);
            }
            throw new UpstreamException(cutBecause, provider + (cutBecause == Kind.STALLED ? " went silent" : " did not finish in time"), e);
        } finally {
            armed.set(false);
            alarm.cancel(false);
        }
    }

    private UpstreamException cancelled() {
        readCancelled = true;
        return new UpstreamException(Kind.BROKEN, "upstream read interrupted", null);
    }

    private void checkActive() {
        if (deadline - System.nanoTime() > 0) return;
        if (!waiting.isEmpty()) interruptedBeforeDelivery = true;
        throw new UpstreamException(Kind.TIMEOUT, provider + " did not finish in time", null);
    }

    private String boundedLine() throws IOException {
        // CR 和 LF 都是分隔符。CRLF 多产生一条空行，read() 自动跳过。
        StringBuilder text = new StringBuilder();
        int ch;
        while ((ch = lines.read()) != -1 && ch != '\n' && ch != '\r') {
            if (text.length() >= MAX_LINE_CHARS) {
                throw new UpstreamException(Kind.BAD_RESPONSE, provider + " exceeded the SSE line limit", null);
            }
            text.append((char) ch);
        }
        // A torn final line must never become chargeable, even if its prefix parses as JSON.
        if (ch == -1 && interrupted) throw cancelled();
        return ch == -1 && text.isEmpty() ? null : text.toString();
    }

    private Piece parse(String data) {
        JsonNode node;
        try {
            node = mapper.readTree(data);
        } catch (JacksonException e) {
            throw new UpstreamException(Kind.BAD_RESPONSE, provider + " sent a piece that is not JSON", e);
        }
        if (!(node instanceof ObjectNode json)) {
            throw new UpstreamException(Kind.BAD_RESPONSE, provider + " sent a piece that is not a JSON object", null);
        }
        // 部分渠道会在正文前后发送空候选的元信息。过滤错误优先，不能吞掉错误帧。
        JsonNode choices = json.path("choices");
        boolean emptyUsage = !json.hasNonNull("usage") || (json.path("usage").isObject() && json.path("usage").isEmpty());
        if (!json.hasNonNull("error") && choices.isArray() && choices.isEmpty() && emptyUsage) {
            if (!spoke || finished) accountBuffered(data);
            return null;
        }
        ChatPayload payload = ChatPayload.read(json, provider, true);
        String text = payload.text();
        if (finished && !text.isEmpty()) {
            throw new UpstreamException(Kind.BAD_RESPONSE, provider + " sent text after finish_reason", null);
        }
        lengthLimited |= "length".equals(json.path("choices").path(0).path("finish_reason").asString(""));
        finished |= payload.finished();
        if (!spoke || finished) {
            // 首段前的 waiting 和结束后 StreamRelay 暂存的 tail 共用一个有界预算。
            accountBuffered(data);
        }
        if (responseId == null && json.path("id").isString()) {
            String candidate = json.path("id").asString("");
            // Never truncate a supplier identifier into a potentially different, valid id.
            if (!candidate.isBlank() && candidate.length() <= 128 && candidate.chars().noneMatch(Character::isISOControl))
                responseId = candidate;
        }
        // On GLM, partial cumulative counters are diagnostic only. Never sum them,
        // leak them into the OpenAI stream, or promote them to a final invoice at EOF.
        if (cumulative && !finished && !emptyUsage && !choices.isEmpty()) {
            Usage current = Usage.in(json);
            if (current != null) interim = current;
            json.remove("usage");
            emptyUsage = true;
        }
        // An interim counter only covers the prefix seen so far. A usage-only trailer
        // can replace it, but later text without a counter invalidates it.
        if (!text.isEmpty() || !emptyUsage) {
            usage = Usage.in(json);
        }
        spoke = spoke || !text.isEmpty();
        return new Piece(json, text);
    }

    private void accountBuffered(String data) {
        bufferedChars += data.length();
        if (++bufferedFrames > MAX_BUFFERED_FRAMES || bufferedChars > MAX_BUFFERED_CHARS) {
            throw new UpstreamException(Kind.BAD_RESPONSE, provider + " exceeded the buffered SSE frame limit", null);
        }
    }
}
