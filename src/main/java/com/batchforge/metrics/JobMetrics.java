package com.batchforge.metrics;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import com.batchforge.control.ConcurrencyMode;
import com.batchforge.job.JobStatus;

/**
 * Job-level performance and reliability metrics, computed from the database (task_attempts, task_results, jobs).
 *
 * @param elapsedSeconds          job creation until its last completion (or now, while it is still running)
 * @param throughputTasksPerSecond succeeded tasks / elapsedSeconds
 * @param retries                 attempts beyond the first, per task (includes rate-limited re-attempts)
 * @param outcomes                attempt count per outcome (SUCCEEDED, RATE_LIMITED, TRANSIENT, AMBIGUOUS, ...)
 */
public record JobMetrics(
        UUID jobId,
        JobStatus status,
        int totalTasks,
        long succeededTasks,
        long deadLetterTasks,
        long cacheHits,
        double elapsedSeconds,
        double throughputTasksPerSecond,
        long attempts,
        long retries,
        long rateLimited,
        Map<String, Long> outcomes,
        Latency latencyMs,
        Spend spend,
        InstanceConcurrency instanceConcurrency
) {

    /** Latency of successful provider calls, in milliseconds. Null when there are none yet. */
    public record Latency(Double avg, Double p50, Double p95, Double p99, Double max) {
    }

    public record Spend(BigDecimal actualUsd, BigDecimal reservedUsd, BigDecimal maxBudgetUsd,
                        BigDecimal estimatedMaxUsd) {
    }

    /** The in-flight limit is shared by all jobs on this instance, so it is reported separately. */
    /** @param rate client request rate (req/s) in ADAPTIVE_RATE mode, otherwise null */
    public record InstanceConcurrency(ConcurrencyMode mode, int limit, int inFlight, int min, int max,
                                      long increases, long decreases, long rateLimitSignals, Double rate) {
    }
}
