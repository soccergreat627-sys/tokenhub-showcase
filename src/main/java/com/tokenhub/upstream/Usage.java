package com.tokenhub.upstream;

import tools.jackson.databind.JsonNode;

/** 上游报的用量：输入多少个 token，输出多少个 token。 */
record Usage(int promptTokens, int completionTokens) {

    /**
     * 从上游的 JSON 里取用量，不能用就给 null。
     * 没有、是 null、不是整数、是负数，都不能用；输入是 0 也不能用：问题不可能没有字，那是有的网关拿 0 占位。
     * 不能当成"用了 0 个"，那等于白送。
     */
    static Usage in(JsonNode json) {
        Integer prompt = count(json.path("usage").path("prompt_tokens"));
        Integer completion = count(json.path("usage").path("completion_tokens"));
        if (prompt == null || completion == null || prompt == 0) return null;
        var usage = json.path("usage");
        if (usage.hasNonNull("total_tokens")) {
            Integer total = count(usage.path("total_tokens"));
            if (total == null || (long) prompt + completion != total.longValue()) return null;
        }
        return new Usage(prompt, completion);
    }

    private static Integer count(JsonNode number) {
        return number.isIntegralNumber() && number.canConvertToInt() && number.intValue() >= 0 ? number.intValue() : null;
    }
}
