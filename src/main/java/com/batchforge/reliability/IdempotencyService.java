package com.batchforge.reliability;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

import com.batchforge.config.SubmissionProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

/**
 * Builds the SHA-256 request fingerprint used for de-duplication and the result cache.
 *
 * <p>The key covers everything that changes the provider's output: cache version, model,
 * the fully rendered prompt (template + input) and generation parameters. Hashing the rendered prompt
 * rather than the raw JSONL line means record ids or unused fields do not defeat the cache.
 * Bumping {@code batchforge.submission.cache-version} invalidates every existing cache entry.
 */
@Component
public class IdempotencyService {

    private final ObjectMapper mapper;
    private final int cacheVersion;

    public IdempotencyService(ObjectMapper mapper, SubmissionProperties properties) {
        this.mapper = mapper;
        this.cacheVersion = properties.cacheVersion();
    }

    public String key(String model, String renderedPrompt, int maxOutputTokens, BigDecimal temperature) {
        Map<String, Object> material = new TreeMap<>();
        material.put("v", cacheVersion);
        material.put("model", model);
        material.put("prompt", renderedPrompt);
        material.put("maxOutputTokens", maxOutputTokens);
        material.put("temperature", temperature.stripTrailingZeros().toPlainString());
        try {
            return sha256Hex(mapper.writeValueAsString(material));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize idempotency material", e);
        }
    }

    static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
