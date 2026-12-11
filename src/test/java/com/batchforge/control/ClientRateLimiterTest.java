package com.batchforge.control;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClientRateLimiterTest {

    private final AtomicLong nanos = new AtomicLong();

    @Test
    void disabledLimiterNeverBlocks() {
        ClientRateLimiter limiter = new ClientRateLimiter(0.2, nanos::get);
        for (int i = 0; i < 1000; i++) {
            assertThat(limiter.tryAcquire()).isTrue();
        }
        assertThat(limiter.rate()).isNull();
    }

    @Test
    void pacesAtTheConfiguredRateWithABoundedBurst() {
        ClientRateLimiter limiter = new ClientRateLimiter(0.2, nanos::get);
        limiter.enable(10);                                  // capacity max(1, 10 x 0.2) = 2
        assertThat(limiter.tryAcquire()).isTrue();           // starts with one token
        assertThat(limiter.tryAcquire()).isFalse();
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(100)); // +1 token at 10/s
        assertThat(limiter.tryAcquire()).isTrue();
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(10));       // a long idle period refills only to capacity
        assertThat(limiter.tryAcquire()).isTrue();
        assertThat(limiter.tryAcquire()).isTrue();
        assertThat(limiter.tryAcquire()).isFalse();
    }

    @Test
    void refundReturnsAToken() {
        ClientRateLimiter limiter = new ClientRateLimiter(0.2, nanos::get);
        limiter.enable(1);
        assertThat(limiter.tryAcquire()).isTrue();
        assertThat(limiter.tryAcquire()).isFalse();
        limiter.refund();
        assertThat(limiter.tryAcquire()).isTrue();
    }

    @Test
    void loweringTheRateShrinksTheBucket() {
        ClientRateLimiter limiter = new ClientRateLimiter(0.2, nanos::get);
        limiter.enable(100);                                 // capacity 20
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(1));
        limiter.setRate(5);                                  // capacity 1
        assertThat(limiter.tryAcquire()).isTrue();
        assertThat(limiter.tryAcquire()).isFalse();
        assertThat(limiter.rate()).isEqualTo(5.0);
    }

    @Test
    void rejectsInvalidRates() {
        ClientRateLimiter limiter = new ClientRateLimiter(0.2, nanos::get);
        assertThatThrownBy(() -> limiter.enable(0)).isInstanceOf(IllegalArgumentException.class);
        limiter.enable(1);
        assertThatThrownBy(() -> limiter.setRate(Double.NaN)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void blockingAcquireWaitsForTokensInRealTime() throws Exception {
        ClientRateLimiter limiter = new ClientRateLimiter(0.2);
        limiter.enable(20);
        long start = System.nanoTime();
        for (int i = 0; i < 11; i++) {
            limiter.acquire();                               // 1 immediate + 10 at 20/s
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertThat(elapsedMs).isBetween(400L, 2_000L);
    }

    @Test
    void disablingReleasesBlockedCallers() throws Exception {
        ClientRateLimiter limiter = new ClientRateLimiter(0.2);
        limiter.enable(0.5);
        limiter.acquire();                                   // next token in ~2 s
        CountDownLatch done = new CountDownLatch(1);
        Thread t = new Thread(() -> {
            try {
                limiter.acquire();
                done.countDown();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        t.start();
        assertThat(done.await(100, TimeUnit.MILLISECONDS)).isFalse();
        limiter.disable();
        assertThat(done.await(1, TimeUnit.SECONDS)).isTrue();
    }
}
