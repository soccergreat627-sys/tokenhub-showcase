package com.tokenhub.upstream;

import com.tokenhub.common.BizException;
import com.tokenhub.entity.ModelRoute;
import com.tokenhub.entity.UpstreamAttempt;
import com.tokenhub.entity.UpstreamProvider;
import com.tokenhub.redis.ProviderCooldown;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.InputStream;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SparkPolicyTest {
    private static final String URL = "https://maas-api.cn-huabei-1.xf-yun.com/v2";
    private final JsonMapper mapper = new JsonMapper();
    private final ObjectNode body = mapper.createObjectNode().put("model", "spark-x2.6");
    private final SparkPolicy policy = new SparkPolicy(true, 1);

    @Test void switchesOnlyAffectTheExactEndpointAndModel() {
        var off = new SparkPolicy(false, 0);
        assertThat(off.outgoing(URL, body)).isSameAs(body);
        assertThat(off.acquire(URL, body, 0, () -> true)).isNull();
        assertThat(policy.outgoing(URL, body).path("thinking").path("type").asString()).isEqualTo("disabled");
        assertThat(body.has("thinking")).isFalse();
        for (var other : List.of(URL + "/", URL + "0", "https://example.org/v2")) {
            assertThat(policy.outgoing(other, body)).isSameAs(body);
            assertThat(policy.acquire(other, body, 0, () -> true)).isNull();
        }
        body.put("model", "spark-x2.6-preview");
        assertThat(policy.outgoing(URL, body)).isSameAs(body);
        assertThat(policy.acquire(URL, body, 0, () -> true)).isNull();
    }

    private SparkPolicy.Slot reserve(long millis) {
        return policy.acquire(URL, body, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis), () -> false);
    }

    @Test void holdsCapacityUntilCloseAndReleasesOnlyOnce() {
        var stream = new UpstreamStream(InputStream.nullInputStream(), "spark", 0, 0, mapper);
        try (var slot = reserve(1000)) { slot.transferTo(stream); }
        assertThatThrownBy(() -> reserve(10)).isInstanceOf(UpstreamException.class);
        stream.close();
        stream.close();
        try (var slot = reserve(1000)) {
            assertThat(slot).isNotNull();
            assertThatThrownBy(() -> reserve(10)).isInstanceOf(UpstreamException.class);
        }
    }

    @Test void stopSkipsPreparationAndOtherExitsReturnCapacity() {
        var routes = mock(RouteSelector.class);
        var recorder = mock(AttemptRecorder.class);
        var client = mock(OpenAiCompatibleClient.class);
        var caller = new UpstreamCaller(routes, recorder, client, mock(ProviderCooldown.class), 1, 1, policy);
        var provider = new UpstreamProvider();
        provider.setBaseUrl(URL);
        var model = new ModelRoute();
        model.setUpstreamModel("spark-x2.6");
        var route = new RouteSelector.Selected(model, provider);
        when(routes.candidates(1L, true)).thenReturn(List.of(route));
        when(routes.candidates(1L)).thenReturn(List.of(route));
        when(client.stopped("stop")).thenReturn(true);
        assertThatThrownBy(() -> caller.open("stop", 1L, body)).isInstanceOf(BizException.class);
        verifyNoInteractions(recorder);
        var attempt = new UpstreamAttempt();
        attempt.setAttemptId("attempt");
        when(recorder.prepare(anyString(), eq(1), eq(route)))
                .thenThrow(new ProcurementLimits.Denied("LIMIT", 1)).thenReturn(attempt);
        when(client.chat(eq(provider), anyString(), eq("attempt"), any(), anyLong()))
                .thenThrow(UpstreamException.badStatus("spark", 400, null, null))
                .thenReturn(new UpstreamResult(null, 1, 1, "ok"));
        assertThatThrownBy(() -> caller.call("a", 1L, body)).isInstanceOf(ProcurementLimits.Denied.class);
        assertThatThrownBy(() -> caller.call("b", 1L, body)).isInstanceOf(UpstreamException.class);
        assertThat(caller.call("c", 1L, body).result().responseId()).isEqualTo("ok");
        try (var slot = reserve(1000)) { assertThat(slot).isNotNull(); }
    }
}
