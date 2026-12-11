package com.batchforge.reliability;

import java.util.concurrent.ThreadLocalRandom;

import com.batchforge.config.RetryProperties;
import org.springframework.stereotype.Component;

/**
 * Retry scheduling: exponential backoff with "equal jitter".
 *
 * <pre>delay = uniform(d/2, d) where d = min(maxDelay, baseDelay * 2^(attempt-1))</pre>
 *
 * A provider-supplied Retry-After always takes precedence over the computed delay.
 */
@Component
public class RetryService {

    private final RetryProperties properties;

    public RetryService(RetryProperties properties) {
        this.properties = properties;
    }

    /** @param attempt 1-based number of the attempt that just failed */
    public long backoffMs(int attempt) {
        return jittered(cappedExponential(properties.baseDelayMs(), properties.maxDelayMs(), attempt));
    }

    public long delayMs(FailureCategory category, int attempt, Long retryAfterMs) {
        if (category == FailureCategory.RATE_LIMITED && retryAfterMs != null) {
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
