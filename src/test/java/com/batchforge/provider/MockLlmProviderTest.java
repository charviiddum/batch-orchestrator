package com.batchforge.provider;

import java.util.concurrent.atomic.AtomicLong;

import com.batchforge.config.MockProviderProperties;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class MockLlmProviderTest {

    private static MockProviderProperties settings(double transientRate, double timeoutRate, double permanentRate,
                                                   double rps) {
        return new MockProviderProperties(42, 0, 0, rps, 1500, transientRate, timeoutRate, permanentRate, 0);
    }

    private static LlmRequest request(String key, int attempt) {
        return new LlmRequest("mock-gpt", "Explain Java concurrency", 100, 0.0, key, attempt);
    }

    @Test
    void returnsDeterministicResponses() {
        MockLlmProvider provider = new MockLlmProvider(settings(0, 0, 0, 0));
        LlmResponse a = provider.generate(request("abcdef0123456789", 1));
        LlmResponse b = provider.generate(request("abcdef0123456789", 1));
        assertThat(a).isEqualTo(b);
        assertThat(a.outputTokens()).isBetween(1, 100);
        assertThat(a.inputTokens()).isEqualTo(TokenEstimator.estimate("Explain Java concurrency"));
    }

    @Test
    void failureInjectionIsDeterministicPerKeyAndAttempt() {
        MockLlmProvider p1 = new MockLlmProvider(settings(0.5, 0, 0, 0));
        MockLlmProvider p2 = new MockLlmProvider(settings(0.5, 0, 0, 0));
        int failures = 0;
        for (int i = 0; i < 200; i++) {
            String key = String.format("%064d", i);
            boolean f1 = fails(p1, key);
            boolean f2 = fails(p2, key);
            assertThat(f1).isEqualTo(f2);
            if (f1) {
                failures++;
            }
        }
        assertThat(failures).isBetween(60, 140);
    }

    @Test
    void poisonPromptsAreAlwaysBadRequests() {
        MockLlmProvider provider = new MockLlmProvider(settings(0, 0, 0, 0));
        ProviderException e = catchThrowableOfType(ProviderException.class, () -> provider.generate(
                new LlmRequest("mock-gpt", "x " + MockLlmProvider.POISON_MARKER, 10, 0, "k", 1)));
        assertThat(e.type()).isEqualTo(ProviderErrorType.BAD_REQUEST);
        assertThat(e.httpStatus()).isEqualTo(400);
    }

    @Test
    void timeoutsAreReportedAsTimeouts() {
        MockLlmProvider provider = new MockLlmProvider(settings(0, 1.0, 0, 0));
        assertThatThrownBy(() -> provider.generate(request("k", 1)))
                .isInstanceOfSatisfying(ProviderException.class,
                        e -> assertThat(e.type()).isEqualTo(ProviderErrorType.TIMEOUT));
    }

    @Test
    void rateLimitReturns429WithRetryAfter() {
        MockLlmProvider provider = new MockLlmProvider(settings(0, 0, 0, 5));
        int limited = 0;
        for (int i = 0; i < 20; i++) {
            try {
                provider.generate(request("k" + i, 1));
            } catch (ProviderException e) {
                assertThat(e.type()).isEqualTo(ProviderErrorType.RATE_LIMITED);
                assertThat(e.httpStatus()).isEqualTo(429);
                assertThat(e.retryAfterMs()).isEqualTo(1500L);
                limited++;
            }
        }
        // Bucket capacity is 5; a burst of 20 in a few ms must mostly be rejected.
        assertThat(limited).isGreaterThanOrEqualTo(14);
    }

    @Test
    void tokenBucketRefillsOverTime() {
        AtomicLong now = new AtomicLong();
        TokenBucket bucket = new TokenBucket(2, now::get);
        assertThat(bucket.tryAcquire()).isTrue();
        assertThat(bucket.tryAcquire()).isTrue();
        assertThat(bucket.tryAcquire()).isFalse();
        now.addAndGet(500_000_000L); // +0.5 s -> +1 token
        assertThat(bucket.tryAcquire()).isTrue();
        assertThat(bucket.tryAcquire()).isFalse();
    }

    private static boolean fails(MockLlmProvider provider, String key) {
        try {
            provider.generate(request(key, 1));
            return false;
        } catch (ProviderException e) {
            return true;
        }
    }
}
