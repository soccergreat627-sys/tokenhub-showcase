package com.tokenhub.stream;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class DeliveryWindowTest {
    @Test void overflowDiscardsTheEntireCaptureButKeepsCountingCommittedOutput() {
        var window = new DeliveryWindow();
        window.captureUpTo(3);
        window.sent("ab");
        window.sent("c");
        assertThat(window.captured()).isEqualTo("abc");
        window.sent("d");
        window.sent("e");
        assertThat(window.captured()).isNull();
        // Four short chunks, including "ab" as one unit. Capture is only for the
        // optional model tokenizer and must not affect the fallback count.
        var uncaptured = new DeliveryWindow();
        for (var part : new String[]{"ab", "c", "d", "e"}) uncaptured.sent(part);
        assertThat(window.latest()).isEqualTo(uncaptured.latest());
        assertThat(window.latest().delivered()).isEqualTo(4);
    }

    @Test void allCommittedTextParticipatesWithoutRoundingUpEachFrame() {
        var window = new DeliveryWindow();
        window.sent("");
        assertThat(window.latest()).isEqualTo(new DeliveryWindow.Count(0, 0));
        for (var part : new String[]{"a","b","c"}) window.sent(part);
        assertThat(window.latest()).isEqualTo(new DeliveryWindow.Count(3, 1));
        window.sent("很长的内容".repeat(50));
        assertThat(window.latest().billable()).isGreaterThan(1);
    }

    @Test void aLongDrainCannotLoseTheBeginningOrDoubleCountTheTail() {
        var window = new DeliveryWindow();
        for (int i=0; i<600; i++) window.sent("字");
        assertThat(window.latest()).isEqualTo(new DeliveryWindow.Count(600,420));
        window.sent("");
        assertThat(window.latest().delivered()).isEqualTo(600);
    }
}
