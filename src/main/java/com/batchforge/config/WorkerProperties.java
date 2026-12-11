package com.batchforge.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param enabled            start the worker pool and background schedulers (heartbeat, reaper, reconciler)
 * @param poolSize           fixed number of worker threads (upper bound for concurrency)
 * @param initialConcurrency initial ConcurrencyGate limit (requests actually in flight)
 */
@ConfigurationProperties(prefix = "batchforge.worker")
public record WorkerProperties(
        boolean enabled,
        int poolSize,
        int initialConcurrency,
        long pollIntervalMs,
        int leaseSeconds,
        int heartbeatSeconds,
        long reaperIntervalMs,
        long reconcileIntervalMs
) {
}
