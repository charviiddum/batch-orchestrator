package com.batchforge.control;

import java.math.BigDecimal;
import java.util.Map;

import com.batchforge.config.PricingProperties;
import com.batchforge.config.PricingProperties.ModelPrice;
import com.batchforge.provider.TokenEstimator;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CostCalculatorTest {

    private final CostCalculator calculator = new CostCalculator(new PricingProperties(
            new ModelPrice(new BigDecimal("1.00"), new BigDecimal("2.00")),
            Map.of("cheap", new ModelPrice(new BigDecimal("0.10"), new BigDecimal("0.20")))));

    @Test
    void actualCostUsesPerMillionPricing() {
        // 1000 in * $1/M + 500 out * $2/M = 0.001 + 0.001
        assertThat(calculator.actualCost("any", 1000, 500)).isEqualByComparingTo("0.002000");
        assertThat(calculator.actualCost("cheap", 1000, 500)).isEqualByComparingTo("0.000200");
    }

    @Test
    void estimateIsAnUpperBoundOfTheMockProvidersActualCost() {
        String prompt = "Explain database indexing in detail with examples";
        int maxOut = 256;
        BigDecimal estimate = calculator.estimateMaxCost("any", prompt, maxOut);
        BigDecimal worstActual = calculator.actualCost("any", TokenEstimator.estimate(prompt), maxOut);
        assertThat(estimate).isGreaterThanOrEqualTo(worstActual);
        assertThat(estimate.scale()).isEqualTo(6);
    }
}
