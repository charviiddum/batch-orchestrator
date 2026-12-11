package com.batchforge.task;

import java.time.OffsetDateTime;
import java.util.UUID;

public record TaskView(
        UUID taskId,
        int lineNo,
        String externalId,
        TaskStatus status,
        int attemptCount,
        int maxAttempts,
        String leaseOwner,
        OffsetDateTime nextAttemptAt,
        String lastError,
        OffsetDateTime updatedAt
) {
}
