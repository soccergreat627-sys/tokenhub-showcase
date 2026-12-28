package com.tokenhub.stream;

import com.tokenhub.upstream.UpstreamStream.Piece;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MemberStreamCommitTest {
    private final ReplayStore store = mock(ReplayStore.class);
    private final DeliveryWindow window = new DeliveryWindow();
    private final MemberStream member = new MemberStream(store,"rid",false,window);
    private final Piece first = chunk(1,"a");

    private static Piece chunk(int part, String text) {
        var event = new JsonMapper().createObjectNode().put("part",part);
        event.putArray("choices").addObject().putObject("delta").put("content",text);
        return new Piece(event,text);
    }

    @Test void theFirstPersistedWordCountsWhenTheReaderIsWokenUp() {
        doAnswer(i -> {
            assertThat(window.latest().delivered()).isEqualTo(1);
            return null;
        }).when(store).published("rid");
        member.start(5, List.of(first));
        verify(store).published("rid");
    }

    @Test void unknownCommitResultDoesNotReuseTheDataCursorForAnError() throws Exception {
        member.start(5, List.of(first));
        var second = chunk(2,"b");
        when(store.append(eq("rid"),eq(2),eq(false),anyList(),anyInt()))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("ack lost"));
        member.send(second);
        assertThatThrownBy(member::flushPage).isInstanceOf(org.springframework.dao.DataAccessResourceFailureException.class);
        member.fail("error");
        member.close();
        var response = new MockHttpServletResponse();
        member.display(response);
        assertThat(response.getContentAsString()).contains("part").doesNotContain("error");
    }
}
