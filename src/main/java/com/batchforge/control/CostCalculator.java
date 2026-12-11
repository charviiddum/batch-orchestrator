package com.batchforge.control;

import java.math.BigDecimal;
import java.math.RoundingMode;

import com.batchforge.config.PricingProperties;
import com.batchforge.config.PricingProperties.ModelPrice;
import com.batchforge.provider.TokenEstimator;
import org.springframework.stereotype.Component;

/**
 * Converts token counts into USD. All money is BigDecimal with 6 decimal places (matches NUMERIC(12,6)).
 */
@Component
public class CostCalculator {

    /** Safety margin on the input-token heuristic, because real tokenizers vary. */
    static final double INPUT_ESTIMATE_MARGIN = 1.25;
    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);

    private final PricingProperties pricing;

    public CostCalculator(PricingProperties pricing) {
        this.pricing = pricing;
    }

    /**
     * Worst-case cost of one request: estimated input tokens (with margin) plus the full output-token cap.
     * Rounded UP so reservations never under-estimate because of rounding.
     */
    public BigDecimal estimateMaxCost(String model, String prompt, int maxOutputTokens) {
        int inputTokens = (int) Math.ceil(TokenEstimator.estimate(prompt) * INPUT_ESTIMATE_MARGIN) + 8;
        return cost(model, inputTokens, maxOutputTokens, RoundingMode.CEILING);
    }

    public BigDecimal actualCost(String model, int inputTokens, int outputTokens) {
        return cost(model, inputTokens, outputTokens, RoundingMode.HALF_UP);
    }

    private BigDecimal cost(String model, int inputTokens, int outputTokens, RoundingMode rounding) {
        ModelPrice price = pricing.priceFor(model);
        BigDecimal in = price.inputPerMillion().multiply(BigDecimal.valueOf(inputTokens));
        BigDecimal out = price.outputPerMillion().multiply(BigDecimal.valueOf(outputTokens));
        return in.add(out).divide(MILLION, 6, rounding);
    }
}
