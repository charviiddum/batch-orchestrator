package com.batchforge.task;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * A task this worker owns. {@code (workerId, leaseVersion)} is the fencing token: every later write
 * (heartbeat, completion) must match it, so a worker whose lease expired cannot overwrite a newer owner.
 */
public record ClaimedTask(
        UUID taskId,
        UUID jobId,
        String workerId,
        long leaseVersion,
        int attemptNo,
        int maxAttempts,
        String model,
        String prompt,
        int maxOutputTokens,
        double temperature,
        String idempotencyKey,
        boolean cacheEnabled,
        BigDecimal reservedCostUsd
) {
}
