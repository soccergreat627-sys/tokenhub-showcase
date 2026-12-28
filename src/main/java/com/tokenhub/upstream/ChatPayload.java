package com.tokenhub.upstream;

import tools.jackson.databind.JsonNode;

import static com.tokenhub.upstream.UpstreamException.Kind.BAD_RESPONSE;
import static com.tokenhub.upstream.UpstreamException.Kind.BROKEN;

/** 两种响应共用同一套文本、单候选和结束原因约束。 */
record ChatPayload(String text, boolean finished) {
    /** 只匹配供应商的结构化错误码。普通错误文案可能包括用户原文。 */
    static boolean filtered(JsonNode error) {
        if (error == null) return false;
        return isFilterCode(error.path("code"))
                || isFilterName(error.path("type").asString(""))
                || isFilterCode(error.path("innererror").path("code"));
    }

    private static boolean isFilterCode(JsonNode value) {
        // 智谱的内容安全错误码 1301 可能是整数或字符串。避免将小数或超长整数截断成 1301。
        if (value.isIntegralNumber()) return value.canConvertToInt() && value.intValue() == 1301;
        if (!value.isString()) return false;
        String code = value.asString();
        return "1301".equals(code) || isFilterName(code);
    }

    private static boolean isFilterName(String code) {
        return "content_filter".equalsIgnoreCase(code)
                || "content_policy_violation".equalsIgnoreCase(code)
                || "ResponsibleAIPolicyViolation".equalsIgnoreCase(code);
    }

    static ChatPayload read(JsonNode json, String provider, boolean streaming) {
        if (json == null || !json.isObject()) {
            throw new UpstreamException(BAD_RESPONSE, provider + " returned no chat object", null);
        }
        if (json.hasNonNull("error")) {
            if (filtered(json.path("error"))) throw UpstreamException.filtered(provider);
            throw new UpstreamException(BROKEN, provider + " returned an error inside a successful HTTP response", null);
        }
        JsonNode choices = json.path("choices");
        if (streaming && json.has("usage") && (choices.isMissingNode() || (choices.isArray() && choices.isEmpty()))) {
            return new ChatPayload("", false); // OpenAI 把最终用量放在独立的一帧。
        }
        if (!choices.isArray() || choices.size() != 1 || !choices.path(0).isObject()) {
            throw new UpstreamException(BAD_RESPONSE, provider + " did not return one chat choice", null);
        }
        JsonNode choice = choices.path(0);
        if (choice.hasNonNull("error")) {
            if (filtered(choice.path("error"))) throw UpstreamException.filtered(provider);
            throw new UpstreamException(BROKEN, provider + " interrupted its answer", null);
        }
        String reason = choice.path("finish_reason").asString("");
        if (choice.hasNonNull("finish_reason") && !choice.path("finish_reason").isString()) {
            throw new UpstreamException(BAD_RESPONSE, provider + " returned an invalid finish_reason", null);
        }
        switch (reason) {
            case "" -> {
                if (!streaming) {
                    throw new UpstreamException(BAD_RESPONSE, provider + " returned no finish_reason", null);
                }
            }
            case "stop", "length" -> { }
            case "content_filter", "sensitive" -> throw UpstreamException.filtered(provider);
            case "aborted", "insufficient_system_resource", "error", "network_error", "cancelled", "canceled" ->
                    throw new UpstreamException(BROKEN, provider + " interrupted its answer: " + reason, null);
            default -> throw new UpstreamException(BAD_RESPONSE, provider + " returned an unsupported finish_reason", null);
        }
        JsonNode part = choice.path(streaming ? "delta" : "message");
        if (!part.isObject() && !(streaming && !reason.isEmpty() && (part.isMissingNode() || part.isNull()))) {
            throw new UpstreamException(BAD_RESPONSE, provider + " returned no chat message", null);
        }
        if ((part.hasNonNull("content") && !part.path("content").isString())
                || (part.hasNonNull("reasoning_content") && !part.path("reasoning_content").isString())
                || part.hasNonNull("function_call") || (part.hasNonNull("tool_calls") && !part.path("tool_calls").isEmpty())
                || (!streaming && !part.has("content") && !part.has("reasoning_content"))) {
            throw new UpstreamException(BAD_RESPONSE, provider + " returned a non-text message", null);
        }
        String text = part.path("content").asString("") + part.path("reasoning_content").asString("");
        return new ChatPayload(text, !reason.isEmpty());
    }
}
