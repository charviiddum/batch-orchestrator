package com.batchforge.job;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Request/response bodies for the job API. */
public final class JobDtos {

    private JobDtos() {
    }

    public record JobSubmission(
            String name,
            String model,
            String promptTemplate,
            BigDecimal maxBudgetUsd,
            Integer maxConcurrency,
            Integer maxAttempts,
            Integer maxOutputTokens,
            BigDecimal temperature,
            Boolean cacheEnabled
    ) {
    }

    public record JobSubmissionResponse(
            UUID jobId,
            JobStatus status,
            int totalTasks,
            int duplicatesSkipped,
            BigDecimal maxBudgetUsd,
            BigDecimal estimatedMaxCostUsd
    ) {
    }

    public record JobStatusResponse(
            UUID jobId,
            String name,
            String model,
            JobStatus status,
            int totalTasks,
            long completedTasks,
            long failedTasks,
            long pendingTasks,
            long runningTasks,
            long retryWaitTasks,
            BigDecimal maxBudgetUsd,
            BigDecimal actualSpendUsd,
            BigDecimal reservedCostUsd,
            double progressPercentage,
            int maxConcurrency,
            int currentConcurrency,
            boolean cacheEnabled,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
    }

    public record BudgetUpdate(BigDecimal maxBudgetUsd) {
    }

    public record Page<T>(List<T> items, int page, int size, long totalItems) {
    }
}
