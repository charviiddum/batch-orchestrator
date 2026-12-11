package com.batchforge.provider;

/**
 * @param requestKey idempotency key of the task (lets the mock make deterministic decisions per request)
 * @param attempt    1-based attempt number
 */
public record LlmRequest(
        String model,
        String prompt,
        int maxOutputTokens,
        double temperature,
        String requestKey,
        int attempt
) {
}
