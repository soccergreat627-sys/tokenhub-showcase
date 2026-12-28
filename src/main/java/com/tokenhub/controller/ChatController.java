package com.tokenhub.controller;

import com.tokenhub.billing.CostCalculator;
import com.tokenhub.billing.ReservationService;
import com.tokenhub.billing.ReserveCommand;
import com.tokenhub.billing.SettlementService;
import com.tokenhub.common.AuthContext;
import com.tokenhub.common.BizException;
import com.tokenhub.common.Principal;
import com.tokenhub.entity.LlmModel;
import com.tokenhub.entity.ModelPricing;
import com.tokenhub.entity.RequestTicket;
import com.tokenhub.interceptor.CallAdmission;
import com.tokenhub.service.ModelCatalogService;
import com.tokenhub.stream.StreamRelay;
import com.tokenhub.upstream.UpstreamCaller;
import com.tokenhub.upstream.UpstreamException;
import com.tokenhub.upstream.UpstreamResult;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.HandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** OpenAI 兼容的聊天接口。方法体就是 docs/api/04 第 3.2 节的 11 步；流式从第 6 步开始交给 StreamRelay（docs/api/08）。 */
@RestController
@RequestMapping({"/v1", "/api/me"})
@RequiredArgsConstructor
public class ChatController {

    /** 错误处理器从这个属性里取单号，放进错误响应。 */
    public static final String REQUEST_ID_ATTR = "tokenhub.requestId";
    /**
     * 只收认得的字段，别的一律 400。没见过的字段可能让上游多收钱，我们却看不出来：
     * OpenAI 的 service_tier 写成 priority，单价就更贵；LiteLLM 的 extra_body，里面的 max_tokens 会盖掉外面的。
     */
    private static final Set<String> KNOWN_FIELDS = Set.of("model", "messages", "max_tokens", "max_completion_tokens", "n", "stream", "stream_options",
            "temperature", "top_p", "stop", "presence_penalty", "frequency_penalty", "seed", "logit_bias", "logprobs", "top_logprobs", "user");

    private final ModelCatalogService catalog;
    private final com.tokenhub.service.InvocationCatalog invocation;
    private final CostCalculator costCalculator;
    private final ReservationService reservationService;
    private final SettlementService settlementService;
    private final UpstreamCaller upstreamCaller;
    private final StreamRelay streamRelay;
    private final com.tokenhub.stream.ReplayStore replayStore;
    private final ObjectMapper mapper;

    @GetMapping("/models")
    public Map<String, Object> models() {
        List<Map<String, Object>> data = catalog.listAvailable().stream()
                .map(m -> Map.<String, Object>of("id", m.name(), "object", "model", "owned_by", "tokenhub",
                        "supportsStreaming", m.supportsStreaming(), "maxOutputTokens", m.maxOutputTokens(),
                        "localSimulation", m.localSimulation()))
                .toList();
        return Map.of("object", "list", "data", data);
    }

    @PostMapping("/chat/completions")
    public ResponseEntity<JsonNode> chat(@RequestBody ObjectNode body,
                                         @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                         HttpServletRequest http, HttpServletResponse response) {
        Principal me = AuthContext.current();                                  // 1. 鉴权拦截器已经放好了

        for (String name : List.of("Idempotency-Key", "X-Stream-Ref")) {
            if (java.util.Collections.list(http.getHeaders(name)).size()>1) bad("duplicate "+name);
        }
        validate(body, idempotencyKey);                                        // 2. 只接受今天能做的
        // 控制台每次发送都会生成幂等键。按 Spring 匹配到的路由判断，SDK 仍遵循密钥策略。
        if ("/api/me/chat/completions".equals(http.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE))
                && (idempotencyKey == null || idempotencyKey.isBlank())) {
            bad("console requests require Idempotency-Key");
        }
        var quote=invocation.quote(body.get("model").asString(),me.keyId(),me.userId(),me.credentialHash());
        if(quote.requiresIdempotency() && (idempotencyKey==null || idempotencyKey.isBlank()))
            bad("this key requires Idempotency-Key");
        ModelPricing pricing=quote.price();

        JsonNode asked = body.hasNonNull("max_tokens") ? body.get("max_tokens") : body.path("max_completion_tokens");   // 新版 SDK 用后一个名字
        int maxOut = asked.isNumber()                                          // 4. 估算
                ? Math.min(asked.asInt(), quote.maxOutputTokens())
                : quote.maxOutputTokens();
        body.put("max_tokens", maxOut);                                        //    上限写进转发的请求体，上游不会超
        boolean stream = body.path("stream").asBoolean(false);
        if (stream) replayStore.requireKey();
        String ref = http.getHeader("X-Stream-Ref");
        if (ref != null) {
            if (!stream || !ref.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))
                bad("X-Stream-Ref requires a lowercase UUID on a stream");
        }
        boolean showUsage = body.path("stream_options").path("include_usage").asBoolean(false);   // 成员自己要不要看用量
        body.remove(List.of("stream", "stream_options", "max_completion_tokens"));   // 这几项由我们说了算：流式的时候再把前两项写回去，上限已经换成上面的 max_tokens 了
        int inputBytes = mapper.writeValueAsBytes(body).length;
        BigDecimal hold = costCalculator.hold(inputBytes, maxOut, pricing);

        RequestTicket ticket = reservationService.reserve(new ReserveCommand( // 5. 事务 1：预留，不够 402，重复 409
                me.userId(), me.keyId(), idempotencyKey, hold,
                quote.modelId(), pricing.getId(), inputBytes, maxOut, stream, ref, CallAdmission.slotId(http)));
        String rid = ticket.getRequestId();
        http.setAttribute(REQUEST_ID_ATTR, rid);

        try {
            if (stream) {
                body.put("stream", true);
                body.putObject("stream_options").put("include_usage", true);       // 不管他要不要，我们都要：算账靠它
                streamRelay.relay(ticket, pricing, body, showUsage, response, CallAdmission.transfer(http));
                return null;                                                       //    响应已经写完了
            }

            var answer = upstreamCaller.call(rid, quote.modelId(), body);
            UpstreamResult result=answer.result();  // 6-8. 一家一家试，直到有一家成功

            BigDecimal cost = costCalculator.cost(result.promptTokens(), result.completionTokens(), pricing);
            if(!settlementService.settleAnswer(rid,cost,answer)) throw BizException.conflict("ALREADY_CLOSED","request already closed");                                   // 9. 事务 3：先结算
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)     //    再回响应。写死是 JSON：不管他 Accept 写了什么，钱都收了
                    .header("X-Request-Id", rid).body(result.body());

        } catch (UpstreamException e) {                                            // 10. 上游失败：释放，网眼翻成 502 / 504
            settlementService.release(rid, "UPSTREAM_" + e.getKind());
            throw e;
        } catch (RuntimeException e) {                                             // 11. 其他任何异常：预留不能悬着
            settlementService.release(rid, e instanceof BizException biz ? biz.getCode() : "INTERNAL_ERROR");   // NO_ROUTE：没有能用的上游，不算网关出错
            throw e;
        }
    }

    private void validate(ObjectNode body, String idempotencyKey) {
        if (idempotencyKey != null && !idempotencyKey.matches("[ -~]{1,64}")) {   // 空格到 ~，就是键盘上打得出来的英文字符。库里这一列最多放 64 个
            bad("Idempotency-Key must be 1 to 64 ASCII characters");
        }
        for (String name : body.propertyNames()) {
            if (!KNOWN_FIELDS.contains(name)) {
                bad(name + " is not supported in strict mode");
            }
        }
        if (body.hasNonNull("stream") && !body.get("stream").isBoolean()) bad("stream must be boolean");
        if (body.hasNonNull("stream_options")) {
            JsonNode options = body.get("stream_options");
            if (!body.path("stream").asBoolean(false) || !options.isObject()
                    || (options.hasNonNull("include_usage") && !options.get("include_usage").isBoolean()))
                bad("invalid stream_options");
            for (String field : options.propertyNames()) {
                if (!"include_usage".equals(field)) bad("unsupported stream option");
            }
        }
        if (body.hasNonNull("max_tokens") && body.hasNonNull("max_completion_tokens"))
            bad("specify only one output limit");
        if (!body.path("model").isString() || body.path("model").asString("").isBlank()) {                       // 没写、写了 null、写成对象或者数组，都算没给
            bad("model is required");
        }
        JsonNode messages = body.path("messages");
        if (!messages.isArray() || messages.isEmpty()) {
            bad("messages must be a non-empty array");
        }
        for (JsonNode m : messages) {
            if (!m.isObject() || !m.path("role").isString()
                    || !Set.of("system","developer","user","assistant").contains(m.path("role").asString()))
                bad("unsupported message role");
            for (String name : m.propertyNames()) {
                if (!Set.of("role","content","name","refusal","function_call","tool_calls").contains(name)
                        || ("refusal".equals(name) && m.hasNonNull(name)))
                    bad("unsupported message field");
                if ("name".equals(name) && m.hasNonNull(name) && (!m.path(name).isString()
                        || !m.path(name).asString().matches("[A-Za-z0-9_-]{1,64}"))) bad("invalid message name");
            }
            boolean calls = m.hasNonNull("tool_calls") && !m.get("tool_calls").toString().equals("[]");   // 空的 [] 不算：有的上游没用工具也这么写，成员会原样放回来
            if (calls || m.hasNonNull("function_call")) {
                bad("tool calls are not supported in strict mode");            // 里面的字上游也收钱，我们估输入的时候却数不到
            }
            if (!m.path("content").isString()) {
                bad("only text content is supported");
            }
        }
        for (String limit : List.of("max_tokens", "max_completion_tokens")) {
            JsonNode n = body.path(limit);
            if (body.hasNonNull(limit) && !(n.isIntegralNumber() && n.canConvertToInt() && n.intValue() > 0)) {
                bad(limit + " must be a positive integer");                    // 写成负数，占的钱就少了
            }
        }
        if (body.hasNonNull("n") && !body.get("n").asString("").equals("1")) { // 占的钱是按一个回答算的。写成 "100 "，我们读不出数，有的上游却当成 100
            bad("n must be 1");
        }
    }

    private static void bad(String message) {
        throw BizException.badRequest("INVALID_REQUEST", message);
    }
}
