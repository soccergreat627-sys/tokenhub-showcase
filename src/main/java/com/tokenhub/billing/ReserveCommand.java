package com.tokenhub.billing;

import java.math.BigDecimal;
/** 预留需要知道的东西。idempotencyKey 可以为 null（客户端没传）。 */
public record ReserveCommand(Long userId, Long apiKeyId, String idempotencyKey, BigDecimal hold,
                             Long modelId, Long pricingId, Integer inputBytes, Integer maxOutputTokens, boolean stream,
                             String stopRef, String slotId) {

    /** 调用方没有提供停止引用或限流名额时，两项都保持为空。 */
    public ReserveCommand(Long userId, Long apiKeyId, String idempotencyKey, BigDecimal hold,
                          Long modelId, Long pricingId, Integer inputBytes, Integer maxOutputTokens, boolean stream) {
        this(userId, apiKeyId, idempotencyKey, hold, modelId, pricingId, inputBytes, maxOutputTokens, stream, null, null);
    }

    /** 功能 3 的测试还在用的旧写法：没有模型信息。 */
    public ReserveCommand(Long userId, Long apiKeyId, String idempotencyKey, BigDecimal hold) {
        this(userId, apiKeyId, idempotencyKey, hold, null, null, null, null, false);
    }
}
