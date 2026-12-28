package com.tokenhub.billing;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class ProviderMeteringTest {
    private final ProviderMetering registry = new ProviderMetering(List.of(
            new GlmMetering(), new BailianMetering("0.25")));

    @Test
    void flashXOnlyTokenizesACompleteCaptureWithinTheInputBound() {
        var strategy = registry.forModel("glm-4-flashx-250414");
        var messages = new JsonMapper().createArrayNode();
        messages.addObject().put("role", "user").put("content", "你好");
        assertThat(strategy.captureLimit()).isEqualTo(GlmTokenizer.MAX_CHARS);
        assertThat(strategy.allowsMinuteTotal()).isTrue();
        assertThat(strategy.cachedInputPrice()).isNull();
        var units = strategy.estimate(messages, "你好", 2, 100);
        assertThat(units.tokenized()).isTrue();
        assertThat(units.output()).isOne();
        var missing = strategy.estimate(messages, null, 2, 100);
        assertThat(missing.tokenized()).isFalse();
        assertThat(missing.output()).isEqualTo(2);
        assertThat(strategy.estimate(messages, "你好", 2, 1).tokenized()).isFalse();
    }

    @Test
    void onlyQwenSnapshotsTheOptionalCacheRate() {
        var qwen = registry.forModel("qwen-flash");
        assertThat(qwen.cachedInputPrice()).isEqualByComparingTo("0.25");
        assertThat(qwen.captureLimit()).isZero();
        assertThat(qwen.allowsMinuteTotal()).isFalse();
        assertThat(new BailianMetering("").cachedInputPrice()).isNull();
        assertThatIllegalArgumentException().isThrownBy(() -> new BailianMetering("-1"));
        assertThatIllegalArgumentException().isThrownBy(() -> new BailianMetering("0.0000001"));
    }

    @Test
    void anUnknownModelDoesNotInheritCaptureDiscountOrMinuteBilling() {
        for (String model : new String[]{null, "spark-x2.6", "glm-4", "new-qwen"}) {
            var policy = registry.forModel(model);
            assertThat(policy.captureLimit()).isZero();
            assertThat(policy.cachedInputPrice()).isNull();
            assertThat(policy.allowsMinuteTotal()).isFalse();
        }
    }

    @Test
    void aNewStrategyCanBeRegisteredWithoutChangingTheRelay() {
        ProviderMeteringStrategy futureModel = "future-v1"::equals;
        var extensible = new ProviderMetering(List.of(futureModel, new GlmMetering()));
        assertThat(extensible.forModel("future-v1")).isSameAs(futureModel);
        assertThat(extensible.forModel("future-v2")).isNotSameAs(futureModel);
    }
}
