package com.tokenhub.billing;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class GlmTokenizerTest {
    private static final JsonMapper MAPPER = new JsonMapper();

    private static ArrayNode prompt(String text) {
        var messages = MAPPER.createArrayNode();
        messages.addObject().put("role", "user").put("content", text);
        return messages;
    }

    @Test
    void templateMatchesHistoricalFlashxProbeTotals() {
        var numbers = prompt("List the integers from 1 to 100 separated by spaces. No introduction.");
        var plain = prompt("Reply with OK.");
        int streaming = GlmTokenizer.estimate(numbers, "").input();
        int regular = GlmTokenizer.estimate(plain, "").input();
        assertThat(streaming).isEqualTo(21);
        assertThat(regular).isEqualTo(9);
        assertThat(97 * streaming + regular).isEqualTo(2046); // docs/bench/flashx32/result.json
        var conversation = prompt("你好");
        conversation.addObject().put("role", "assistant").put("content", "hello");
        assertThat(GlmTokenizer.estimate(conversation, "")).isEqualTo(new GlmTokenizer.Estimate(9, 0));
    }

    @Test
    void publicGlmReferenceCountsIncludeDigitsSpacesAndMixedUnicode() {
        var messages = prompt("你好");
        assertThat(GlmTokenizer.estimate(messages, "你好").output()).isOne();
        assertThat(GlmTokenizer.estimate(messages, "你好，世界！").output()).isEqualTo(4);
        assertThat(GlmTokenizer.estimate(messages, "用户主动停止后，查询上游用量。").output()).isEqualTo(9);
        assertThat(GlmTokenizer.estimate(messages, "Redis 🚀 和 Java").output()).isEqualTo(6);
        assertThat(GlmTokenizer.estimate(messages, "123456789012").output()).isEqualTo(7);
        assertThat(GlmTokenizer.estimate(messages, "  hello   world").output()).isEqualTo(4);
        assertThat(GlmTokenizer.estimate(messages, "1 2 3 4 5 6 7 8 9 10").output()).isEqualTo(19);
    }

    @Test
    void largeRunsAreBoundedWithoutTruncatingOrSplittingUtf8() {
        var messages = prompt("你好");
        int max = GlmTokenizer.MAX_CHARS;
        assertThat(GlmTokenizer.supports(messages, max)).isTrue();
        assertThat(GlmTokenizer.estimate(messages, "啊".repeat(max)).output()).isEqualTo(max / 2);
        assertThat(GlmTokenizer.supports(messages, max + 1)).isFalse();
        assertThat(GlmTokenizer.supports(prompt("a".repeat(max + 1)), 0)).isFalse();
        assertThat(GlmTokenizer.supports(MAPPER.createArrayNode(), 0)).isFalse();
        assertThatIllegalArgumentException().isThrownBy(() -> GlmTokenizer.estimate(messages, "a".repeat(max + 1)));
    }

    @Test
    void sharedVocabularyDoesNotMixConcurrentRequests() {
        var messages = prompt("你好");
        var outputs = IntStream.range(0, 32).parallel()
                .map(i -> GlmTokenizer.estimate(messages, "你好".repeat(i)).output())
                .toArray();
        assertThat(outputs).containsExactly(IntStream.range(0, 32).toArray());
    }
}
