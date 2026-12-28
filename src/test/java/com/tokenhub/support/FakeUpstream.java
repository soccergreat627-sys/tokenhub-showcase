package com.tokenhub.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * 测试里用的假上游：进程内起一个 HTTP 服务，说 OpenAI 协议，端口随机。
 * 和 mock-upstream 项目的区别：这个不用单独启动，测试自带，所以测试在任何机器上都能跑。
 * 它看上游模型名决定怎么表现：叫 "fail-500" 就回 500，叫 "ok" 就一切正常，下面一个一个写着。
 * 不是流式的：固定用量 prompt 9 / completion 64。
 * 流式的（请求里有 "stream":true）：照 DeepSeek 的样子，一个字发一段。prompt 9，说了几个字 completion 就是几。
 */
public final class FakeUpstream implements AutoCloseable {

    static {
        System.setProperty("sun.net.httpserver.nodelay", "true");     // 再短的一段也马上发走，不然系统会攒几段一起发
    }

    public static final int PROMPT_TOKENS = 9;
    public static final int COMPLETION_TOKENS = 64;
    public static final String OK_MODEL = "ok";
    public static final String FAIL_MODEL = "fail-500";
    /** 磨蹭 2 秒才回 500。测试里几家一共只有 3 秒，留给下一家的就不到一半了。 */
    public static final String SLOW_FAIL_MODEL = "slow-fail-500";
    /** 回 400：请求自己写错了，换谁都一样。 */
    public static final String REJECT_MODEL = "reject-400";
    /** 回 429，并且说 20 秒以后再来。 */
    public static final String BUSY_MODEL = "busy-429";
    /** 回 401：网关存的钥匙坏了。 */
    public static final String BAD_KEY_MODEL = "bad-key-401";
    /** 回 403：钥匙是好的，就是不让用这一个模型。 */
    public static final String FORBIDDEN_MODEL = "forbidden-403";
    /** 发完响应头就不动了，正文永远不来：给看门狗用。 */
    public static final String HANG_MODEL = "hang";
    /**
     * 下面三种都回 200，但答案没法用：是一个网页（中间的网关出错时经常这样）、没有用量、用量写的是 null。
     * 流式的时候，后两种是好好地说完了，[DONE] 也来了，就是没报用量。
     */
    public static final String HTML_MODEL = "html-200";
    public static final String NO_USAGE_MODEL = "no-usage-200";
    public static final String NULL_USAGE_MODEL = "null-usage-200";
    /** 用量写的是 0 和 0：有的网关不知道用量，就拿 0 占位。 */
    public static final String ZERO_USAGE_MODEL = "zero-usage-200";
    /** 说了话，用量却写输入 9、输出 0：也是占位，照着收，说的话就白送了。 */
    public static final String ZERO_OUTPUT_MODEL = "zero-output-200";
    /** 真的一个字都没说，用量也是输入 9、输出 0：这个是对的，只收输入的钱。 */
    public static final String NOTHING_TO_SAY_MODEL = "nothing-to-say-200";

    // ---------- 下面这些只有流式才不一样，不是流式的请求碰到它们，和 ok 一样 ----------

    /** 用量单独放在最后一段，那一段的 choices 是空的：OpenAI 的放法。 */
    public static final String OPENAI_STYLE_MODEL = "stream-openai-style";
    /** 字和字之间一直发 ": keep-alive" 和空行，隔多久都不断。 */
    public static final String KEEP_ALIVE_MODEL = "stream-keep-alive";
    /** 用量报了，[DONE] 还没来，线断了。 */
    public static final String CUT_AFTER_USAGE_MODEL = "stream-cut-after-usage";
    /** 只说了"说完了"，用量还没来，线断了。 */
    public static final String CUT_BEFORE_USAGE_MODEL = "stream-cut-before-usage";
    /** 单帧正文与报告一次返回，迟迟不发 [DONE]。报告比本地估算小，用于验证双向封顶。 */
    public static final String SLOW_TAIL_MODEL = "stream-slow-tail";
    /** 整篇回答和"说完了"在同一段里，没有用量。 */
    public static final String ONE_PIECE_MODEL = "stream-one-piece";
    /** 每说一个字，都报一次"到目前为止"的用量：一个好好说完，一个说了 3 个字线就断了。 */
    public static final String PARTIAL_USAGE_MODEL = "stream-partial-usage";
    public static final String RUNNING_USAGE_MODEL = "stream-running-usage";
    public static final String RUNNING_USAGE_CUT_MODEL = "stream-running-usage-cut";
    /** 会思考的模型：字都放在 reasoning_content 里。想了 3 段，线断了。 */
    public static final String THINKING_MODEL = "stream-thinking";
    /** 一个字都没说就出毛病：什么都不回，连响应头都没有；只说了"我是 assistant"线就断了；只说了这个就没动静了。 */
    public static final String MUTE_MODEL = "stream-mute";
    public static final String CUT_BEFORE_WORDS_MODEL = "stream-cut-before-words";
    public static final String STALL_BEFORE_WORDS_MODEL = "stream-stall-before-words";
    /** 说了 3 个字才出毛病：线断了、没动静了、好好地结束了但是没说"说完了"也没有 [DONE]、发来一段 {"error"}、发来一段不是 JSON 的。 */
    public static final String CUT_MODEL = "stream-cut";
    public static final String STALL_MODEL = "stream-stall";
    public static final String ENDS_EARLY_MODEL = "stream-ends-early";
    public static final String ERROR_PIECE_MODEL = "stream-error-piece";
    public static final String NOT_JSON_MODEL = "stream-not-json";
    /** 一段里塞 100 个汉字，不是一段一个 token。说了 3 段，线断了。 */
    public static final String LONG_PIECES_MODEL = "stream-long-pieces";

    /** 不特意用 speak 改，一个流式的回答就说 5 个字，中间不停。 */
    public static final int WORDS = 5;
    /** 半路出毛病的，都是说完第 3 个字的时候。 */
    public static final int WORDS_BEFORE_FAULT = 3;

    private static final long HANG_MILLIS = 30_000;
    private static final Pattern MODEL = Pattern.compile("\"model\":\"([^\"]*)\"");

    private static final String OK_BODY = "{\"id\":\"chatcmpl-fake\",\"object\":\"chat.completion\",\"model\":\"ok\","
            + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"hi\"},\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":" + PROMPT_TOKENS + ",\"completion_tokens\":" + COMPLETION_TOKENS
            + ",\"total_tokens\":" + (PROMPT_TOKENS + COMPLETION_TOKENS) + "}}";
    private static final String HTML_BODY = "<html><body><h1>502 Bad Gateway</h1></body></html>";
    private static final String NO_USAGE_BODY = "{\"id\":\"chatcmpl-fake\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"hi\"}}]}";
    private static final String NULL_USAGE = "{\"prompt_tokens\":null,\"completion_tokens\":null}";
    private static final String NULL_USAGE_BODY = "{\"id\":\"chatcmpl-fake\",\"choices\":[],\"usage\":" + NULL_USAGE + "}";
    private static final String ZERO_USAGE = "{\"prompt_tokens\":0,\"completion_tokens\":0,\"total_tokens\":0}";
    private static final String ZERO_USAGE_BODY = NULL_USAGE_BODY.replace(NULL_USAGE, ZERO_USAGE);
    private static final String ZERO_OUTPUT_BODY = OK_BODY.replace("\"completion_tokens\":" + COMPLETION_TOKENS, "\"completion_tokens\":0");
    private static final String NOTHING_TO_SAY_BODY = ZERO_OUTPUT_BODY
            .replace("\"content\":\"hi\"", "\"content\":\"\"")
            .replace("\"total_tokens\":" + (PROMPT_TOKENS + COMPLETION_TOKENS), "\"total_tokens\":" + PROMPT_TOKENS);
    private static final String FAIL_BODY = "{\"error\":{\"message\":\"injected failure\",\"type\":\"server_error\"}}";

    private final HttpServer server;
    private final AtomicInteger requests = new AtomicInteger();
    private final Map<String, Integer> requestsByModel = new ConcurrentHashMap<>();
    private final List<String> sent = new CopyOnWriteArrayList<>();
    private final BlockingQueue<Integer> hangUps = new LinkedBlockingQueue<>();
    private final Set<InetSocketAddress> callers = ConcurrentHashMap.newKeySet();
    private volatile String lastRequest;
    private volatile boolean askedForHttp2;
    private volatile int words = WORDS;
    private volatile int millisBetween;

    public FakeUpstream() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::answer);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());   // 一个装死的请求不能堵住别的请求
        server.start();
    }

    private void answer(HttpExchange exchange) throws IOException {
        requests.incrementAndGet();
        callers.add(exchange.getRemoteAddress());
        askedForHttp2 |= exchange.getRequestHeaders().containsKey("HTTP2-Settings");
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        lastRequest = body;
        Matcher name = MODEL.matcher(body);
        String model = name.find() ? name.group(1) : "";
        requestsByModel.merge(model, 1, Integer::sum);

        switch (model) {
            case FAIL_MODEL -> whole(exchange, 500, FAIL_BODY);
            case SLOW_FAIL_MODEL -> {
                sleep(2000);
                whole(exchange, 500, FAIL_BODY);
            }
            case REJECT_MODEL -> whole(exchange, 400, FAIL_BODY);
            case BAD_KEY_MODEL -> whole(exchange, 401, FAIL_BODY);
            case FORBIDDEN_MODEL -> whole(exchange, 403, FAIL_BODY);
            case BUSY_MODEL -> {
                exchange.getResponseHeaders().add("Retry-After", "20");
                whole(exchange, 429, FAIL_BODY);
            }
            case HTML_MODEL -> whole(exchange, 200, HTML_BODY);
            case HANG_MODEL -> {
                exchange.sendResponseHeaders(200, 0);                 // 0 = 分块传输：头先走，正文长度未知
                exchange.getResponseBody().flush();                   // 把头推出去，然后装死
                sleep(HANG_MILLIS);
                exchange.close();
            }
            default -> {
                if (body.contains("\"stream\":true")) {
                    stream(exchange, model, body.contains("\"include_usage\":true"));
                } else {
                    whole(exchange, 200, switch (model) {
                        case NO_USAGE_MODEL -> NO_USAGE_BODY;
                        case NULL_USAGE_MODEL -> NULL_USAGE_BODY;
                        case ZERO_USAGE_MODEL -> ZERO_USAGE_BODY;
                        case ZERO_OUTPUT_MODEL -> ZERO_OUTPUT_BODY;
                        case NOTHING_TO_SAY_MODEL -> NOTHING_TO_SAY_BODY;
                        default -> OK_BODY;
                    });
                }
            }
        }
    }

    /** 一次发完。 */
    private static void whole(HttpExchange exchange, int status, String answer) throws IOException {
        byte[] out = answer.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, out.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(out);
        }
    }

    // ---------- 流式 ----------

    private void stream(HttpExchange exchange, String model, boolean usageAsked) throws IOException {
        if (model.equals(MUTE_MODEL)) {
            sleep(HANG_MILLIS);
        }
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
        exchange.sendResponseHeaders(200, 0);
        Talk talk = new Talk(model, exchange.getResponseBody());
        try {
            talk.run(usageAsked);
        } catch (IOException e) {
            hangUps.add(talk.said);                                   // 写不进去了：网关把线掐了
            throw e;
        }
        exchange.close();                                             // 好好地结束
    }

    /** 一次流式的回答：报身份 → 一个字一个字地说 → "说完了"和用量 → [DONE]。走到该出毛病的地方就出毛病。 */
    private final class Talk {

        private final String model;
        private final OutputStream out;
        private final int total = words;
        private int said;                                             // 发出去几个字了

        Talk(String model, OutputStream out) {
            this.model = model;
            this.out = out;
        }

        void run(boolean usageAsked) throws IOException {
            send(piece("{\"role\":\"assistant\",\"content\":\"\"}", "null", "null"));
            if (model.equals(CUT_BEFORE_WORDS_MODEL)) {
                throw cut();
            }
            if (model.equals(STALL_BEFORE_WORDS_MODEL)) {
                sleep(HANG_MILLIS);
                return;
            }
            if (model.equals(SLOW_TAIL_MODEL)) {
                pause();
                send(piece("{\"content\":\"正文只发送一次\"}", "\"stop\"",
                        "{\"prompt_tokens\":2,\"completion_tokens\":1,\"total_tokens\":3}"));
                sleep(HANG_MILLIS);
                return;
            }
            if (model.equals(ONE_PIECE_MODEL)) {
                pause();
                send(piece("{\"content\":\"" + text(total) + "\"}", "\"stop\"", "null"));
                send("[DONE]");
                return;
            }
            while (said < total && !model.equals(NOTHING_TO_SAY_MODEL)) {
                pause();
                boolean reportsAsItGoes = usageAsked && (model.equals(RUNNING_USAGE_MODEL) || model.equals(RUNNING_USAGE_CUT_MODEL)
                        || (model.equals(PARTIAL_USAGE_MODEL) && said == 0));
                send(piece("{\"" + (model.equals(THINKING_MODEL) ? "content\":null,\"reasoning_content" : "content") + "\":\""
                        + (model.equals(LONG_PIECES_MODEL) ? "长".repeat(100) : word(said + 1)) + "\"}", "null", reportsAsItGoes ? usage(said + 1) : "null"));
                said++;
                if (said == WORDS_BEFORE_FAULT && breaksDown()) {
                    return;
                }
            }
            pause();
            finish(usageAsked);
            if (model.equals(CUT_AFTER_USAGE_MODEL) || model.equals(CUT_BEFORE_USAGE_MODEL)) {
                throw cut();
            }
            send("[DONE]");
            sleep(30);                                                // 结束标记比 [DONE] 晚一点点，真的上游也是这样
        }

        /** 半路出毛病。返回 true 就是不往下说了。 */
        private boolean breaksDown() throws IOException {
            switch (model) {
                case CUT_MODEL, LONG_PIECES_MODEL, THINKING_MODEL, RUNNING_USAGE_CUT_MODEL -> throw cut();
                case STALL_MODEL -> sleep(HANG_MILLIS);
                case ERROR_PIECE_MODEL -> send(FAIL_BODY);
                case NOT_JSON_MODEL -> send(HTML_BODY);
                case ENDS_EARLY_MODEL -> { }
                default -> {
                    return false;
                }
            }
            return true;
        }

        /** "说完了"和用量。网关没要用量，就不给：真的上游也是这样。 */
        private void finish(boolean usageAsked) throws IOException {
            String usage = usageAsked ? usage(said) : "null";
            switch (model) {
                case OPENAI_STYLE_MODEL -> {
                    send(piece("{}", "\"stop\"", "null"));
                    if (usageAsked) {
                        pause();
                        send("{\"id\":\"chatcmpl-fake\",\"object\":\"chat.completion.chunk\",\"model\":\"" + model + "\",\"choices\":[],\"usage\":" + usage + "}");
                    }
                }
                case NO_USAGE_MODEL, CUT_BEFORE_USAGE_MODEL, PARTIAL_USAGE_MODEL -> send(piece("{\"content\":\"\"}", "\"stop\"", "null"));
                case NULL_USAGE_MODEL -> send(piece("{\"content\":\"\"}", "\"stop\"", NULL_USAGE));
                case ZERO_USAGE_MODEL -> send(piece("{\"content\":\"\"}", "\"stop\"", ZERO_USAGE));
                case ZERO_OUTPUT_MODEL -> send(piece("{\"content\":\"\"}", "\"stop\"", usage(0)));
                default -> send(piece("{\"content\":\"\"}", "\"stop\"", usage));
            }
        }

        private static String usage(int completionTokens) {
            return "{\"prompt_tokens\":" + PROMPT_TOKENS + ",\"completion_tokens\":" + completionTokens + ",\"total_tokens\":" + (PROMPT_TOKENS + completionTokens) + "}";
        }

        private String piece(String delta, String finishReason, String usage) {
            return "{\"id\":\"chatcmpl-fake\",\"object\":\"chat.completion.chunk\",\"model\":\"" + model + "\",\"choices\":[{\"index\":0,\"delta\":"
                    + delta + ",\"finish_reason\":" + finishReason + "}],\"usage\":" + usage + "}";
        }

        private void send(String data) throws IOException {
            sent.add(data);
            write("data: " + data + "\n\n");
        }

        private void write(String text) throws IOException {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        /** 说下一段之前停一会儿。keep-alive 那种，停着的时候每 100 毫秒报一次平安。 */
        private void pause() throws IOException {
            if (!model.equals(KEEP_ALIVE_MODEL)) {
                sleep(millisBetween);
                return;
            }
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millisBetween);
            do {
                write(": keep-alive\n\n\n");
                sleep(Math.min(millisBetween, 100));
            } while (System.nanoTime() < until);
        }

        /** 断线：处理函数抛异常出去，JDK 的 HttpServer 就直接关掉连接，不发结束标记。 */
        private IllegalStateException cut() {
            sleep(100);                                               // 等网关把前面的收完。JDK 的客户端一看到断线，还没读的就不给了
            return new IllegalStateException("cut on purpose");
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------- 给测试用的 ----------

    /** 到 /v1 为止，和 providers.base_url 的约定一致。 */
    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    /** 从现在起，流式的回答说多少个字，字和字之间停多少毫秒。说得又长又慢，才来得及在半路上做点什么。 */
    public void speak(int words, int millisBetween) {
        this.words = words;
        this.millisBetween = millisBetween;
    }

    private static String word(int i) {
        return "字" + i;
    }

    /** 说了这么多个字，连起来应该是什么：字1字2字3…… */
    public static String text(int words) {
        return IntStream.rangeClosed(1, words).mapToObj(FakeUpstream::word).collect(Collectors.joining());
    }

    /** 收到过多少个请求。402 的测试靠它证明"上游一个请求都没收到"。 */
    public int requests() {
        return requests.get();
    }

    /** 其中用这个模型名来的有几个。 */
    public int requests(String model) {
        return requestsByModel.getOrDefault(model, 0);
    }

    /** 网关一共开了几条连接来找它。 */
    public int connections() {
        return callers.size();
    }

    /** 网关有没有提过想换成 HTTP/2。 */
    public boolean askedForHttp2() {
        return askedForHttp2;
    }

    /** 最近一个请求的原文。 */
    public String lastRequest() {
        return lastRequest;
    }

    /** 流式里 data: 后面的原文，按发出去的顺序，包括 [DONE]。 */
    public List<String> sent() {
        return sent;
    }

    /** 等网关来掐线，返回当时说到第几个字了。5 秒还没掐就是 null。装死的时候什么都不写，所以那时候被掐了它不知道。 */
    public Integer hungUpAfter() throws InterruptedException {
        return hangUps.poll(5, TimeUnit.SECONDS);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
