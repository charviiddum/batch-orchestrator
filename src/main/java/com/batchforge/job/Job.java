package com.batchforge.job;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

public record Job(
        UUID id,
        String name,
        String model,
        String promptTemplate,
        JobStatus status,
        int totalTasks,
        int completedTasks,
        int failedTasks,
        BigDecimal maxBudgetUsd,
        BigDecimal reservedCostUsd,
        BigDecimal actualSpendUsd,
        int maxConcurrency,
        int maxAttempts,
        int maxOutputTokens,
        BigDecimal temperature,
        boolean cacheEnabled,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt
) {
}
