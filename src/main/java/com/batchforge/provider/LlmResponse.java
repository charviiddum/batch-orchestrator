package com.batchforge.provider;

/**
 * Provider output. Cost is not part of the response: the orchestrator derives it from token usage
 * and the configured price table, so budget accounting is identical for every provider.
 */
public record LlmResponse(
        String content,
        int inputTokens,
        int outputTokens,
        String requestId
) {
}
