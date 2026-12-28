package com.tokenhub.upstream;

import com.tokenhub.entity.ModelRoute;
import com.tokenhub.entity.UpstreamAttempt;
import com.tokenhub.entity.UpstreamProvider;
import com.tokenhub.mapper.UpstreamAttemptMapper;
import com.tokenhub.redis.ProviderCooldown;
import com.tokenhub.service.ProviderSecrets;
import com.tokenhub.stream.StreamStops;
import com.tokenhub.support.FakeUpstream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LocalTimeoutTest {
    private final JsonMapper mapper = new JsonMapper();

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void expiredBeforeHttpIsNeverBilledOrSent(boolean stream) throws Exception {
        var db = mock(UpstreamAttemptMapper.class);
        when(db.finish(any())).thenReturn(1);
        var recorder = new AttemptRecorder(null, null, db, null, null);
        var secrets = mock(ProviderSecrets.class);
        var client = new OpenAiCompatibleClient(mapper, 1, secrets, mock(StreamStops.class),
                new com.tokenhub.billing.ProviderMetering(java.util.List.of()));
        var provider = new UpstreamProvider();
        var upstream = new FakeUpstream();
        try {
            provider.setBaseUrl(upstream.baseUrl());
            var body = mapper.createObjectNode().put("stream", stream);
            var attempt = new UpstreamAttempt();
            long expired = System.nanoTime() - 1;
            assertThatExceptionOfType(UpstreamException.class).isThrownBy(() -> {
                if (stream) client.openStream(provider,"rid","id",body,expired);
                else client.chat(provider,"rid","id",body,expired);
            }).satisfies(e -> {
                assertThat(e.getKind()).isEqualTo(UpstreamException.Kind.LOCAL_TIMEOUT);
                assertThat(e.isRetryable()).isFalse();
                recorder.failed(attempt, e);
            });
            verifyNoInteractions(secrets);
            assertThat(upstream.requests()).isZero();
            verify(db).finish(attempt);
            assertThat(attempt.getState()).isEqualTo("FAILED");
            assertThat(attempt.getCost()).isZero();
            assertThat(attempt.getErrorType()).isEqualTo("LOCAL_TIMEOUT");

            var sent = new UpstreamAttempt();
            recorder.failed(sent, new UpstreamException(UpstreamException.Kind.TIMEOUT,"after dispatch",null));
            assertThat(sent.getState()).isEqualTo("UNKNOWN");
            assertThat(sent.getCost()).isNull();
        } finally {
            upstream.close();
        }
    }

    @Test void noRoutePenaltyOrRetryForALocalDeadline() {
        var routes = mock(RouteSelector.class);
        var recorder = mock(AttemptRecorder.class);
        var client = mock(OpenAiCompatibleClient.class);
        var cooldown = mock(ProviderCooldown.class);
        var caller = new UpstreamCaller(routes, recorder, client, cooldown, 30, 30, new SparkPolicy(false,0));
        var provider = new UpstreamProvider();
        var route = new RouteSelector.Selected(new ModelRoute(), provider);
        when(routes.candidates(1L)).thenReturn(List.of(route, route));
        var a = new UpstreamAttempt();
        a.setAttemptId("attempt");
        when(recorder.prepare("rid",1,route)).thenReturn(a);
        var failure = new UpstreamException(UpstreamException.Kind.LOCAL_TIMEOUT,"expired before dispatch",null);
        when(client.chat(eq(provider), eq("rid"), eq("attempt"), any(), anyLong())).thenThrow(failure);
        assertThatThrownBy(() -> caller.call("rid",1L,mapper.createObjectNode())).isSameAs(failure);
        verify(recorder).failed(a,failure);
        verify(recorder,times(1)).prepare(anyString(),anyInt(),any());
        verifyNoInteractions(cooldown);
    }
}
