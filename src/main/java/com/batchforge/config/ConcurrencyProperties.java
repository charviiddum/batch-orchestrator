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
 *                               rejected task) until it expires; applies in every mode
 * @param rate                   settings of the ADAPTIVE_RATE mode; null means {@link RateControl#DEFAULTS}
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
        boolean pauseOnRetryAfter,
        RateControl rate
) {

    /**
     * ADAPTIVE_RATE settings (requests per second). Tuned with the calibrated model in docs/simulation.
     *
     * @param initial          starting rate
     * @param additiveIncrease rate added per healthy window (after slow start)
     * @param window           successes per observation window
     * @param decreaseFactor   on a 429 the rate becomes at most {@code rate x decreaseFactor}
     * @param measuredFactor   ... and at most {@code (non-429 responses in the last second) x measuredFactor}
     * @param cooldownMs       minimum time between two decreases
     * @param burstSeconds     client bucket capacity, in seconds of the current rate (minimum one token)
     * @param slowStart        double the rate per window until the first 429 or latency signal
     */
    public record RateControl(double initial, double min, double max, double additiveIncrease, int window,
                              double decreaseFactor, double measuredFactor, long cooldownMs, double burstSeconds,
                              boolean slowStart) {

        public static final RateControl DEFAULTS =
                new RateControl(5.0, 0.5, 200.0, 0.5, 10, 0.75, 0.95, 1000, 0.2, true);
    }

    public RateControl rateOrDefaults() {
        return rate == null ? RateControl.DEFAULTS : rate;
    }
}
