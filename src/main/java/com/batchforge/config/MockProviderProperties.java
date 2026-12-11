package com.batchforge.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Behaviour of the mock LLM provider. Also used as the runtime-reconfigurable settings object.
 *
 * @param rateLimitPerSecond   simulated provider request-rate limit (token bucket); 0 disables it
 * @param transientErrorRate   probability of an HTTP 500/503 per attempt
 * @param timeoutRate          probability of a timeout (ambiguous outcome) per attempt
 * @param permanentErrorRate   probability of an HTTP 400 per attempt
 */
@ConfigurationProperties(prefix = "batchforge.provider.mock")
public record MockProviderProperties(
        long seed,
        long latencyMeanMs,
        long latencyJitterMs,
        double rateLimitPerSecond,
        long retryAfterMs,
        double transientErrorRate,
        double timeoutRate,
        double permanentErrorRate,
        long timeoutMs
) {
}
