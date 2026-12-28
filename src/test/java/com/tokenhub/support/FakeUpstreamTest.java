package com.tokenhub.support;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 假上游自己先得靠得住。不经过网关，成员直接连它，看每种表现在网线上到底是什么样。不用 Spring，一两秒跑完。 */
@Timeout(20)
class FakeUpstreamTest {

    private FakeUpstream upstream;

    @BeforeEach
    void start() throws Exception {
        upstream = new FakeUpstream();
    }

    @AfterEach
    void stop() {
        upstream.close();
    }

    private StreamingChat ask(String model) throws Exception {
        return StreamingChat.open(upstream.baseUrl(), "x", null,
                "{\"model\":\"" + model + "\",\"messages\":[],\"stream\":true,\"stream_options\":{\"include_usage\":true}}");
    }

    @Test
    void aNormalAnswerLooksLikeDeepSeek() throws Exception {
        try (StreamingChat chat = ask(FakeUpstream.OK_MODEL)) {
            chat.readAll();
            assertThat(chat.events()).hasSize(1 + 5 + 1 + 1);                 // 报身份、5 个字、说完了、[DONE]
            assertThat(chat.events().getFirst()).contains("\"role\":\"assistant\"", "\"content\":\"\"", "\"usage\":null");
            assertThat(chat.events().get(6)).contains("\"finish_reason\":\"stop\"", "\"prompt_tokens\":9,\"completion_tokens\":5");
            assertThat(chat.text()).isEqualTo("字1字2字3字4字5");
            assertThat(chat.done()).isTrue();
        }
        assertThat(upstream.requests(FakeUpstream.OK_MODEL)).isEqualTo(1);
        assertThat(upstream.requests(FakeUpstream.CUT_MODEL)).isZero();
    }

    @Test
    void openAiPutsUsageInAPieceOfItsOwn() throws Exception {
        try (StreamingChat chat = ask(FakeUpstream.OPENAI_STYLE_MODEL)) {
            chat.readAll();
            assertThat(chat.events().get(6)).contains("\"finish_reason\":\"stop\"", "\"usage\":null");
            assertThat(chat.events().get(7)).contains("\"choices\":[]", "\"completion_tokens\":5");
            assertThat(chat.done()).isTrue();
        }
    }

    /** 断线：读着读着抛异常，不是好好地读到头。 */
    @ParameterizedTest
    @CsvSource({FakeUpstream.CUT_MODEL + ", 3", FakeUpstream.RUNNING_USAGE_CUT_MODEL + ", 3", FakeUpstream.CUT_BEFORE_WORDS_MODEL + ", 0", FakeUpstream.CUT_BEFORE_USAGE_MODEL + ", 5", FakeUpstream.CUT_AFTER_USAGE_MODEL + ", 5"})
    void aCutIsABrokenConnection(String model, int words) throws Exception {
        try (StreamingChat chat = ask(model)) {
            assertThatThrownBy(chat::readAll).isInstanceOf(IOException.class);
            assertThat(chat.words()).isEqualTo(words);
            assertThat(chat.done()).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {FakeUpstream.ENDS_EARLY_MODEL, FakeUpstream.ERROR_PIECE_MODEL})
    void someAnswersJustStopWithoutSayingSo(String model) throws Exception {
        try (StreamingChat chat = ask(model)) {
            chat.readAll();                                                   // 好好地读到头，没有异常
            assertThat(chat.words()).isEqualTo(3);
            assertThat(chat.finishReason()).isNull();
            assertThat(chat.done()).isFalse();
            assertThat(chat.error() != null).isEqualTo(model.equals(FakeUpstream.ERROR_PIECE_MODEL));
        }
    }

    @Test
    void itNoticesWhenItIsHungUpOn() throws Exception {
        upstream.speak(500, 20);
        try (StreamingChat chat = ask(FakeUpstream.OK_MODEL)) {
            chat.readWords(5);
        }
        assertThat(upstream.hungUpAfter()).isBetween(5, 50);
    }
}
