package com.tokenhub.billing;

import com.tokenhub.entity.ModelPricing;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CostCalculatorTest {

    private final CostCalculator calc = new CostCalculator();

    private static ModelPricing pricing(String in, String out) {
        ModelPricing p = new ModelPricing();
        p.setInputPerMillion(new BigDecimal(in));
        p.setOutputPerMillion(new BigDecimal(out));
        return p;
    }

    @Test
    void holdAndCostFollowTheFormulas() {
        ModelPricing p = pricing("1.000000", "2.000000");
        assertThat(calc.hold(33, 64, p)).isEqualByComparingTo("0.000161");    // (33×1 + 64×2) / 1e6
        assertThat(calc.cost(9, 64, p)).isEqualByComparingTo("0.000137");     // (9×1 + 64×2) / 1e6
        assertThat(calc.cost(9, 64, p)).isLessThan(calc.hold(33, 64, p));     // 严格模式：实收 ≤ 预留
    }

    @Test
    void resultHasTwelveDecimalsAndNeverRounds() {
        assertThat(calc.cost(1, 1, pricing("0.27", "1.1")).scale()).isEqualTo(12);
        assertThatThrownBy(() -> calc.cost(1, 0, pricing("0.1234567", "0")))   // 7 位小数的价：公式放不下，直接报错
                .isInstanceOf(ArithmeticException.class);
    }
}