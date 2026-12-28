package com.tokenhub.upstream;

import com.tokenhub.upstream.UpstreamException.Kind;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/** 读上游的那一层，单独拿出来测的只有这一样：别的都在 StreamingTest 里，连着真的端口一起测了。 */
class UpstreamStreamTest {

    @Test
    void cancelledTransportDoesNotStartAnotherReadOrPublishAnUnterminatedFrame() {
        String frame = """
                data: {"choices":[{"delta":{"content":"你好"}}]}

                """;
        byte[] bytes = (frame + frame + frame.stripTrailing()).getBytes(StandardCharsets.UTF_8);
        var input = new ByteArrayInputStream(bytes) {
            int reads;
            @Override public int available() { return 0; }
            @Override public int read(byte[] sink, int offset, int size) {
                if (++reads > 1) throw new AssertionError("New network read after cancellation");
                return super.read(sink,offset,size);
            }
        };
        long budget = Duration.ofSeconds(5).toNanos();
        try (var stream = new UpstreamStream(input,"local",System.nanoTime()+budget,budget,new JsonMapper())) {
            stream.waitForFirstWord();
            stream.interruptRead();
            assertThat(stream.takeInitialPage().getFirst().text()).isEqualTo("你好");
            assertThat(stream.next().text()).isEqualTo("你好");
            assertThatExceptionOfType(UpstreamException.class).isThrownBy(stream::next);
            assertThat(stream.readCancelled()).isTrue();
            assertThat(input.reads).isEqualTo(1);
        }
    }

    /** 到时间了，已经收进来的也不再往外给。不然成员读得慢，网关手里又攒着几段，"最多 10 分钟"就管不住了。 */
    @Test
    void whenTimeIsUpEvenWhatHasArrivedIsNotHandedOut() throws Exception {
        byte[] threeWords = "data: {\"choices\":[{\"delta\":{\"content\":\"字\"}}]}\n\n".repeat(3).getBytes(StandardCharsets.UTF_8);
        long deadline = System.nanoTime() - 1;                                // 时间已经到了，三个字也早就在这里了
        try (UpstreamStream stream = new UpstreamStream(new ByteArrayInputStream(threeWords), "fake", deadline, Duration.ofSeconds(60).toNanos(), new JsonMapper())) {
            assertThatExceptionOfType(UpstreamException.class).isThrownBy(stream::next)
                    .satisfies(e -> assertThat(e.getKind()).isEqualTo(Kind.TIMEOUT));
        }
    }
}
