package com.batchforge.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "batchforge.submission")
public record SubmissionProperties(
        int maxLines,
        int maxPromptChars,
        int cacheVersion,
        String defaultModel,
        int defaultMaxConcurrency,
        int defaultMaxAttempts,
        int defaultMaxOutputTokens
) {
}
