package com.batchforge.reliability;

import java.util.concurrent.ThreadLocalRandom;

import com.batchforge.config.RetryProperties;
import org.springframework.stereotype.Component;

/**
 * Retry scheduling: exponential backoff with "equal jitter".
 *
 * <pre>delay = uniform(d/2, d) where d = min(maxDelay, baseDelay * 2^(attempt-1))</pre>
 *
 * A provider-supplied Retry-After takes precedence for 429s (unless disabled for benchmarking).
 * Settings can be swapped at runtime via the admin API.
 */
@Component
public class RetryService {

    private final RetryProperties defaults;
    private volatile RetryProperties settings;

    public RetryService(RetryProperties properties) {
        this.defaults = properties;
        this.settings = properties;
    }

    public RetryProperties settings() {
        return settings;
    }

    public void configure(RetryProperties newSettings) {
        if (newSettings.baseDelayMs() < 0 || newSettings.maxDelayMs() < newSettings.baseDelayMs()) {
            throw new IllegalArgumentException("require 0 <= baseDelayMs <= maxDelayMs");
        }
        this.settings = newSettings;
    }

    public void reset() {
        this.settings = defaults;
    }

    /** @param attempt 1-based number of the attempt that just failed */
    public long backoffMs(int attempt) {
        RetryProperties s = settings;
        return jittered(cappedExponential(s.baseDelayMs(), s.maxDelayMs(), attempt));
    }

    public long delayMs(FailureCategory category, int attempt, Long retryAfterMs) {
        if (category == FailureCategory.RATE_LIMITED && retryAfterMs != null && settings.honorRetryAfter()) {
            return retryAfterMs;
        }
        return backoffMs(attempt);
    }

    static long cappedExponential(long base, long cap, int attempt) {
        int exponent = Math.max(0, Math.min(attempt - 1, 30));
        long raw = base * (1L << exponent);
        return Math.min(cap, raw < 0 ? cap : raw);
    }

    static long jittered(long delay) {
        if (delay <= 1) {
            return Math.max(0, delay);
        }
        return ThreadLocalRandom.current().nextLong(delay / 2, delay + 1);
    }
}
