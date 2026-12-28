package com.tokenhub.upstream;

import tools.jackson.databind.JsonNode;

/** 上游成功返回：原样的 JSON（要原封不动回给成员；流式早就一段段发完了，是 null）、从 usage 里抠出来的两个数、上游给的编号。 */
public record UpstreamResult(JsonNode body, int promptTokens, int completionTokens, String responseId) {}
