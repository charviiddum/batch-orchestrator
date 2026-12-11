package com.batchforge.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "batchforge.retry")
public record RetryProperties(long baseDelayMs, long maxDelayMs) {
}
