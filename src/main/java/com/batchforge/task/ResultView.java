package com.batchforge.task;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

public record ResultView(
        UUID taskId,
        int lineNo,
        String externalId,
        String content,
        int inputTokens,
        int outputTokens,
        BigDecimal actualCostUsd,
        boolean fromCache,
        String providerRequestId,
        OffsetDateTime completedAt
) {
}
