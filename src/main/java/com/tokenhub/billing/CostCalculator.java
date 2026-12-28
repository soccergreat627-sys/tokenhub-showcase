package com.tokenhub.billing;

import com.tokenhub.entity.ModelPricing;
import com.tokenhub.entity.ModelRoute;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** 严格模式的两条公式。全程 BigDecimal；最后 setScale(12, UNNECESSARY) 当断言：真发生了舍入，说明价格录错了位数。 */
@Component
public class CostCalculator {

    public static final int SCALE = 12;
    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);

    /** 预留：调上游之前，按字节数和输出上限算一个上界。 */
    public BigDecimal hold(int inputBytes, int maxOutputTokens, ModelPricing pricing) {
        return perMillion(inputBytes, maxOutputTokens, pricing);
    }

    /** 精确费用：上游回来之后，按它报的 token 数算。 */
    public BigDecimal cost(int promptTokens, int completionTokens, ModelPricing pricing) {
        return perMillion(promptTokens, completionTokens, pricing);
    }

    /** 平台成本：我们付给上游多少。路由上没填进价就算不出来，返回 null。 */
    public BigDecimal routeCost(int promptTokens, int completionTokens, ModelRoute route) {
        if (route.getCostInputPerMillion() == null || route.getCostOutputPerMillion() == null) {
            return null;
        }
        return perMillion(promptTokens, completionTokens, route.getCostInputPerMillion(), route.getCostOutputPerMillion());
    }

    private static BigDecimal perMillion(int inputUnits, int outputUnits, ModelPricing p) {
        return perMillion(inputUnits, outputUnits, p.getInputPerMillion(), p.getOutputPerMillion());
    }

    private static BigDecimal perMillion(int inputUnits, int outputUnits, BigDecimal inputPrice, BigDecimal outputPrice) {
        BigDecimal total = BigDecimal.valueOf(inputUnits).multiply(inputPrice)
                .add(BigDecimal.valueOf(outputUnits).multiply(outputPrice));
        return total.divide(MILLION, SCALE, RoundingMode.UNNECESSARY);
    }
}