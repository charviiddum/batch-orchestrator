package com.batchforge.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "batchforge.provider.openai")
public record OpenAiProperties(
        boolean enabled,
        String baseUrl,
        String apiKey,
        int requestTimeoutSeconds
) {
}
