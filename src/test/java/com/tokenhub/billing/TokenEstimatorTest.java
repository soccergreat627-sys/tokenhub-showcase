package com.tokenhub.billing;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** 上游没报用量时，我们自己怎么数。系数是拿 DeepSeek 的真实用量算出来的，见 docs/api/08 第 3.5 节。 */
class TokenEstimatorTest {

    private static final JsonMapper MAPPER = new JsonMapper();

    private static ArrayNode messages(String... contents) {
        ArrayNode messages = MAPPER.createArrayNode();
        for (String content : contents) {
            messages.addObject().put("role", "user").put("content", content);
        }
        return messages;
    }

    @Test
    void stoppedInputUsesTheChosenMeterAndNoTemplatePadding() {
        assertThat(TokenEstimator.stoppedInput(messages("用一句话介绍一下你自己"), true)).isEqualTo(9);
        assertThat(TokenEstimator.stoppedInput(messages("用一句话介绍一下你自己"), false)).isEqualTo(7);
        assertThat(TokenEstimator.stoppedInput(messages("abcd", "abcd"), true)).isEqualTo(3);
        assertThat(TokenEstimator.stoppedInput(messages(""), false)).isZero();
        assertThat(TokenEstimator.stoppedInput(messages("ab"), false)).isOne();
    }

    @Test
    void fragmentationCannotInflateEstimatedBillingBeyondTheLengthBudget() {
        TokenEstimator.Output output = new TokenEstimator.Output();
        assertThat(output.billable(0)).isZero();
        for (int i = 0; i < 100; i++) output.add("x");
        assertThat(output.billable(100)).isEqualTo(22);
        assertThat(output.billable(8)).isEqualTo(8);
    }

    @Test
    void onePieceIsOneTokenHoweverShortOrLongTheWord() {
        assertThat(TokenEstimator.piece("新加坡")).isEqualTo(1);
        assertThat(TokenEstimator.piece("。")).isEqualTo(1);
        assertThat(TokenEstimator.piece(" understanding")).isEqualTo(1);
        assertThat(TokenEstimator.piece("")).isZero();                                  // "我是 assistant" 那一段没有字，不算
    }

    @Test
    void aPieceTooLongToBeOneTokenIsCountedByItsLength() {
        assertThat(TokenEstimator.piece("新加坡是一个位于东南亚的城市国家")).isEqualTo(11);     // 16 个汉字 × 0.7 = 11.2
    }

    /** 写代码、画表格，模型会一口气吐一长串空格。上游只算 1 个 token，按长度数就多收了。 */
    @Test
    void aLongRunOfBlanksIsOneToken() {
        assertThat(TokenEstimator.piece(" ".repeat(23))).isEqualTo(1);
        assertThat(TokenEstimator.piece("\n" + " ".repeat(40) + "return")).isEqualTo(1);
    }

    @Test
    void aPromptIsCountedByLengthPlusThreePerMessage() {
        assertThat(TokenEstimator.prompt(messages("用一句话介绍新加坡"))).isEqualTo(10);         // 9 × 0.7 + 3 = 9.3，不足一个算一个
        assertThat(TokenEstimator.prompt(messages("hello world"))).isEqualTo(6);          // 11 × 0.22 + 3 = 5.42
        assertThat(TokenEstimator.prompt(messages("hi", "hi"))).isEqualTo(7);             // 每条消息都要加 3
    }

    /** 占钱的时候，输入是按字节数占的。估出来的要是比字节还多，占的钱就不够了。 */
    @Test
    void anEstimateNeverExceedsTheBytesTheHoldWasMadeFor() {
        for (String text : new String[]{"", "a", "汉", "😀😀😀", "hello world", "用一句话介绍新加坡", "　，。！", "\n\n\n\t"}) {
            ArrayNode messages = messages(text, text);
            assertThat(TokenEstimator.prompt(messages)).as(text)
                    .isLessThanOrEqualTo(messages.toString().getBytes(StandardCharsets.UTF_8).length);
        }
    }
}
