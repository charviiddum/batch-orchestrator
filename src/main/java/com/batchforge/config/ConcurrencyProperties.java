package com.batchforge.config;

import com.batchforge.control.ConcurrencyMode;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * AIMD controller settings. The starting limit is {@code batchforge.worker.initial-concurrency} and the upper
 * bound can never exceed {@code batchforge.worker.pool-size} (there are no more threads than that).
 *
 * @param successWindow          number of successful requests observed before deciding to increase
 * @param latencyThresholdMs     a window whose mean success latency exceeds this is treated as overload
 * @param decreaseCooldownMs     after a decrease, further decreases are ignored for this long, so a burst of
 *                               429s from requests that were already in flight only halves the limit once
 */
@ConfigurationProperties(prefix = "batchforge.concurrency")
public record ConcurrencyProperties(
        ConcurrencyMode mode,
        int min,
        int max,
        int additiveIncrease,
        double rateLimitDecreaseFactor,
        double latencyDecreaseFactor,
        long latencyThresholdMs,
        int successWindow,
        long decreaseCooldownMs
) {
}
