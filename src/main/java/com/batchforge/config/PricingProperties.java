package com.batchforge.config;

import java.math.BigDecimal;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Model prices in USD per one million tokens. */
@ConfigurationProperties(prefix = "batchforge.pricing")
public record PricingProperties(ModelPrice defaultPrice, Map<String, ModelPrice> models) {

    public record ModelPrice(BigDecimal inputPerMillion, BigDecimal outputPerMillion) {
    }

    public ModelPrice priceFor(String model) {
        if (models != null && models.containsKey(model)) {
            return models.get(model);
        }
        return defaultPrice;
    }
}
