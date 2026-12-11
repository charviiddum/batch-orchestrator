package com.batchforge.config;

import com.batchforge.control.ConcurrencyMode;
import com.batchforge.control.DecreaseRounding;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * AIMD controller settings. The starting limit is {@code batchforge.worker.initial-concurrency} and the upper
 * bound can never exceed {@code batchforge.worker.pool-size} (there are no more threads than that).
 *
 * @param successWindow          number of successful requests observed before deciding to increase
 * @param latencyThresholdMs     a window whose mean success latency exceeds this is treated as overload
 * @param decreaseCooldownMs     after a decrease, further decreases are ignored for this long, so a burst of
 *                               429s from requests that were already in flight only halves the limit once
 * @param decreaseRounding       FLOOR or CEIL (see {@link DecreaseRounding}); null means CEIL
 * @param pauseOnRetryAfter      a 429 carrying Retry-After pauses ALL new provider requests (not just the
 *                               rejected task) until it expires; applies in FIXED and ADAPTIVE mode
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
        long decreaseCooldownMs,
        DecreaseRounding decreaseRounding,
        boolean pauseOnRetryAfter
) {
}
