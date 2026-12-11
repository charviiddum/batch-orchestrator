package com.batchforge.provider;

import java.util.SplittableRandom;

import com.batchforge.config.MockProviderProperties;
import org.springframework.stereotype.Component;

/**
 * Configurable fake LLM used for development, tests and benchmarks.
 *
 * <p>Determinism: latency, failure injection and output length are derived from
 * {@code hash(seed, requestKey, attempt)}, so the same task on the same attempt always behaves the same,
 * regardless of thread scheduling. The rate limiter is time-based and therefore NOT deterministic.
 *
 * <p>Prompts containing {@value #POISON_MARKER} always fail with HTTP 400 (poison-input testing).
 */
@Component
public class MockLlmProvider implements LlmProvider {

    public static final String POISON_MARKER = "__POISON__";

    private final MockProviderProperties defaults;
    private volatile State state;

    private record State(MockProviderProperties settings, TokenBucket limiter) {
    }

    public MockLlmProvider(MockProviderProperties properties) {
        this.defaults = properties;
        configure(properties);
    }

    /** Restores the configured (application.yml) behaviour. */
    public void reset() {
        configure(defaults);
    }

    /** Replace the behaviour at runtime (used by tests and benchmarks). Resets the rate limiter. */
    public void configure(MockProviderProperties settings) {
        TokenBucket limiter = settings.rateLimitPerSecond() > 0 ? new TokenBucket(settings.rateLimitPerSecond()) : null;
        this.state = new State(settings, limiter);
    }

    public MockProviderProperties settings() {
        return state.settings();
    }

    @Override
    public LlmResponse generate(LlmRequest request) {
        State current = state;
        MockProviderProperties s = current.settings();

        // Rate limiting happens before any work, like a real API gateway.
        if (current.limiter() != null && !current.limiter().tryAcquire()) {
            throw new ProviderException(ProviderErrorType.RATE_LIMITED, 429, s.retryAfterMs(),
                    "mock provider: rate limit exceeded");
        }

        SplittableRandom random = new SplittableRandom(mix(s.seed(), request.requestKey(), request.attempt()));
        long latency = Math.max(0, s.latencyMeanMs()
                + Math.round((random.nextDouble() * 2 - 1) * s.latencyJitterMs()));
        double roll = random.nextDouble();

        if (request.prompt().contains(POISON_MARKER)) {
            sleep(latency);
            throw new ProviderException(ProviderErrorType.BAD_REQUEST, 400, null, "mock provider: invalid prompt");
        }
        if (roll < s.permanentErrorRate()) {
            sleep(latency);
            throw new ProviderException(ProviderErrorType.BAD_REQUEST, 400, null, "mock provider: injected permanent error");
        }
        roll -= s.permanentErrorRate();
        if (roll < s.timeoutRate()) {
            sleep(s.timeoutMs());
            throw new ProviderException(ProviderErrorType.TIMEOUT, null, null, "mock provider: injected timeout");
        }
        roll -= s.timeoutRate();
        if (roll < s.transientErrorRate()) {
            sleep(latency);
            int status = random.nextBoolean() ? 500 : 503;
            throw new ProviderException(ProviderErrorType.SERVER_ERROR, status, null,
                    "mock provider: injected HTTP " + status);
        }

        sleep(latency);
        int inputTokens = TokenEstimator.estimate(request.prompt());
        int outputTokens = 1 + random.nextInt(Math.max(1, request.maxOutputTokens()));
        String keyPrefix = request.requestKey().substring(0, Math.min(12, request.requestKey().length()));
        String preview = request.prompt().length() > 60 ? request.prompt().substring(0, 60) + "..." : request.prompt();
        String content = "[mock " + request.model() + "] response to: " + preview;
        String requestId = "mock-" + keyPrefix + "-" + request.attempt();
        return new LlmResponse(content, inputTokens, outputTokens, requestId);
    }

    static long mix(long seed, String key, int attempt) {
        long h = seed;
        h = 31 * h + (key == null ? 0 : key.hashCode());
        h = 31 * h + attempt;
        return h;
    }

    private static void sleep(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProviderException(ProviderErrorType.TIMEOUT, null, "mock provider: interrupted", e);
        }
    }
}
