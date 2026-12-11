package com.batchforge.reliability;

import com.batchforge.config.RetryProperties;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RetryServiceTest {

    private final RetryService retry = new RetryService(new RetryProperties(1000, 30_000, true));

    @Test
    void exponentialGrowthIsCapped() {
        assertThat(RetryService.cappedExponential(1000, 30_000, 1)).isEqualTo(1000);
        assertThat(RetryService.cappedExponential(1000, 30_000, 2)).isEqualTo(2000);
        assertThat(RetryService.cappedExponential(1000, 30_000, 5)).isEqualTo(16_000);
        assertThat(RetryService.cappedExponential(1000, 30_000, 6)).isEqualTo(30_000);
        assertThat(RetryService.cappedExponential(1000, 30_000, 500)).isEqualTo(30_000);
    }

    @RepeatedTest(50)
    void jitterStaysWithinHalfToFullDelay() {
        long delay = retry.backoffMs(3); // nominal 4000
        assertThat(delay).isBetween(2000L, 4000L);
    }

    @Test
    void retryAfterTakesPrecedenceForRateLimits() {
        assertThat(retry.delayMs(FailureCategory.RATE_LIMITED, 1, 7_500L)).isEqualTo(7_500L);
        assertThat(retry.delayMs(FailureCategory.RATE_LIMITED, 1, null)).isBetween(500L, 1000L);
        assertThat(retry.delayMs(FailureCategory.TRANSIENT, 1, 7_500L)).isBetween(500L, 1000L);
    }

    @Test
    void immediateRetryBaselineIgnoresRetryAfter() {
        RetryService naive = new RetryService(new RetryProperties(1000, 30_000, true));
        naive.configure(new RetryProperties(0, 0, false));
        assertThat(naive.delayMs(FailureCategory.RATE_LIMITED, 3, 7_500L)).isZero();
        assertThat(naive.backoffMs(5)).isZero();
        naive.reset();
        assertThat(naive.delayMs(FailureCategory.RATE_LIMITED, 3, 7_500L)).isEqualTo(7_500L);
    }
}
