package com.batchforge.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param honorRetryAfter use the provider's Retry-After for 429s (false + baseDelayMs=0 gives the naive
 *                        "immediate retry" strategy used as a benchmark baseline)
 */
@ConfigurationProperties(prefix = "batchforge.retry")
public record RetryProperties(long baseDelayMs, long maxDelayMs, boolean honorRetryAfter) {
}
