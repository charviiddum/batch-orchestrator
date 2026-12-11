package com.batchforge.provider;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import com.batchforge.config.OpenAiProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Calls any OpenAI-compatible {@code /chat/completions} endpoint (OpenAI, vLLM, a free local Ollama, ...).
 * Disabled unless {@code batchforge.provider.openai.enabled=true}.
 */
@Component
@ConditionalOnProperty(prefix = "batchforge.provider.openai", name = "enabled", havingValue = "true")
public class OpenAiCompatibleProvider implements LlmProvider {

    private final OpenAiProperties properties;
    private final ObjectMapper mapper;
    private final HttpClient client;

    public OpenAiCompatibleProvider(OpenAiProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    @Override
    public LlmResponse generate(LlmRequest request) {
        String body = toJson(Map.of(
                "model", request.model(),
                "messages", List.of(Map.of("role", "user", "content", request.prompt())),
                "max_tokens", request.maxOutputTokens(),
                "temperature", request.temperature()));

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(trimSlash(properties.baseUrl()) + "/chat/completions"))
                .timeout(Duration.ofSeconds(properties.requestTimeoutSeconds()))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (properties.apiKey() != null && !properties.apiKey().isBlank()) {
            builder.header("Authorization", "Bearer " + properties.apiKey());
        }

        HttpResponse<String> response;
        try {
            response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (HttpConnectTimeoutException | ConnectException e) {
            // The request was never delivered: safe to treat as a plain transient failure.
            throw new ProviderException(ProviderErrorType.SERVER_ERROR, null, "connection failed: " + e.getMessage(), e);
        } catch (HttpTimeoutException e) {
            // Sent but no response: the provider may have executed (and billed) it.
            throw new ProviderException(ProviderErrorType.TIMEOUT, null, "request timed out", e);
        } catch (IOException e) {
            throw new ProviderException(ProviderErrorType.TIMEOUT, null, "I/O error: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException(ProviderErrorType.TIMEOUT, null, "interrupted", e);
        }

        int status = response.statusCode();
        if (status == 200) {
            return parse(response.body());
        }
        String snippet = response.body() == null ? "" : response.body().substring(0, Math.min(500, response.body().length()));
        ProviderErrorType type = switch (status) {
            case 429 -> ProviderErrorType.RATE_LIMITED;
            case 408 -> ProviderErrorType.TIMEOUT;
            case 400, 404, 413, 422 -> ProviderErrorType.BAD_REQUEST;
            case 401, 403 -> ProviderErrorType.AUTH;
            default -> status >= 500 ? ProviderErrorType.SERVER_ERROR : ProviderErrorType.UNKNOWN;
        };
        Long retryAfter = parseRetryAfterMs(response.headers().firstValue("retry-after-ms").orElse(null),
                response.headers().firstValue("retry-after").orElse(null));
        throw new ProviderException(type, status, retryAfter, "HTTP " + status + ": " + snippet);
    }

    private LlmResponse parse(String body) {
        try {
            JsonNode root = mapper.readTree(body);
            String content = root.path("choices").path(0).path("message").path("content").asText("");
            int in = root.path("usage").path("prompt_tokens").asInt(TokenEstimator.estimate(content));
            int out = root.path("usage").path("completion_tokens").asInt(TokenEstimator.estimate(content));
            String id = root.path("id").asText(null);
            return new LlmResponse(content, in, out, id);
        } catch (JsonProcessingException e) {
            throw new ProviderException(ProviderErrorType.UNKNOWN, 200, "unparseable provider response", e);
        }
    }

    static Long parseRetryAfterMs(String retryAfterMs, String retryAfterSeconds) {
        try {
            if (retryAfterMs != null) {
                return Math.max(0, (long) Double.parseDouble(retryAfterMs.trim()));
            }
            if (retryAfterSeconds != null) {
                return Math.max(0, (long) (Double.parseDouble(retryAfterSeconds.trim()) * 1000));
            }
        } catch (NumberFormatException ignored) {
            // HTTP-date form is not supported; fall back to local backoff.
        }
        return null;
    }

    private String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String trimSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
