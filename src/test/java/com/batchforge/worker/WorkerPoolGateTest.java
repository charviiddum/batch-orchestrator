package com.batchforge.worker;

import java.util.concurrent.atomic.AtomicInteger;

import com.batchforge.config.WorkerProperties;
import com.batchforge.control.ClientRateLimiter;
import com.batchforge.control.ConcurrencyGate;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The pool has more threads than the gate allows; the gate, not the thread count, bounds in-flight work. */
class WorkerPoolGateTest {

    @Test
    void inFlightWorkFollowsTheGateLimitAsItChanges() throws Exception {
        AtomicInteger current = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        Worker worker = mock(Worker.class);
        when(worker.processNextDetailed(anyString())).thenAnswer(invocation -> {
            int now = current.incrementAndGet();
            peak.accumulateAndGet(now, Math::max);
            Thread.sleep(5);
            current.decrementAndGet();
            return Worker.WorkResult.PROVIDER_CALL;
        });

        ConcurrencyGate gate = new ConcurrencyGate(3, 1, 12);
        WorkerProperties props = new WorkerProperties(true, 12, 3, 10, 30, 10, 5000, 2000);
        WorkerPool pool = new WorkerPool(worker, gate, new ClientRateLimiter(0.2), new WorkerId(), props);
        pool.start();
        try {
            Thread.sleep(300);
            assertThat(peak.get()).isEqualTo(3);

            gate.setLimit(8);
            Thread.sleep(300);
            assertThat(peak.get()).isEqualTo(8);

            gate.setLimit(2);
            Thread.sleep(100);             // let calls admitted under the old limit finish
            peak.set(0);
            Thread.sleep(300);
            assertThat(peak.get()).isEqualTo(2);
        } finally {
            pool.stop();
        }
        assertThat(pool.isRunning()).isFalse();
    }

    /**
     * Regression test for benchmark v3: threads must not collect rate tokens while a Retry-After pause holds them,
     * or they all fire together when it lifts.
     */
    @Test
    void threadsDoNotHoardRateTokensDuringAPause() throws Exception {
        java.util.concurrent.ConcurrentLinkedQueue<Long> callTimes = new java.util.concurrent.ConcurrentLinkedQueue<>();
        Worker worker = mock(Worker.class);
        when(worker.processNextDetailed(anyString())).thenAnswer(invocation -> {
            callTimes.add(System.nanoTime());
            Thread.sleep(2);
            return Worker.WorkResult.PROVIDER_CALL;
        });
        ConcurrencyGate gate = new ConcurrencyGate(16, 1, 16);
        ClientRateLimiter limiter = new ClientRateLimiter(0.2);
        limiter.enable(40);                                  // bucket capacity max(1, 40 x 0.2) = 8
        WorkerPool pool = new WorkerPool(worker, gate, limiter, new WorkerId(),
                new WorkerProperties(true, 16, 16, 5, 30, 10, 5000, 2000));
        pool.start();
        long pauseEnd;
        try {
            Thread.sleep(300);
            gate.pauseFor(600);
            pauseEnd = System.nanoTime() + 600_000_000L;
            Thread.sleep(900);
        } finally {
            pool.stop();
        }
        long burst = callTimes.stream()
                .filter(t -> t >= pauseEnd - 5_000_000L && t <= pauseEnd + 60_000_000L)
                .count();
        // Before the fix each of the 16 threads held a token through the pause, so 16 + the full bucket (8) went out
        // together (25-26 measured). Now only the bucket plus what the rate adds in 60 ms (~2) can (10 measured).
        assertThat(burst).isLessThanOrEqualTo(14);
        assertThat(callTimes.stream().filter(t -> t > pauseEnd - 590_000_000L && t < pauseEnd - 5_000_000L).count())
                .isZero();                                   // nothing is sent while paused
    }

    @Test
    void rateLimiterPacesProviderCallsButNotIdlePolling() throws Exception {
        AtomicInteger providerCalls = new AtomicInteger();
        AtomicInteger polls = new AtomicInteger();
        Worker worker = mock(Worker.class);
        when(worker.processNextDetailed(anyString())).thenAnswer(invocation -> {
            // every third poll finds work; the others find nothing and must not consume a rate token
            if (polls.incrementAndGet() % 3 == 0) {
                providerCalls.incrementAndGet();
                return Worker.WorkResult.PROVIDER_CALL;
            }
            return Worker.WorkResult.NONE;
        });
        ConcurrencyGate gate = new ConcurrencyGate(8, 1, 8);
        ClientRateLimiter limiter = new ClientRateLimiter(0.2);
        limiter.enable(20);
        WorkerPool pool = new WorkerPool(worker, gate, limiter, new WorkerId(),
                new WorkerProperties(true, 8, 8, 5, 30, 10, 5000, 2000));
        pool.start();
        try {
            Thread.sleep(1_000);
        } finally {
            pool.stop();
        }
        // ~20 provider calls in one second (plus the initial token), regardless of 8 threads
        assertThat(providerCalls.get()).isBetween(12, 26);
        assertThat(polls.get()).isGreaterThan(providerCalls.get());
    }
}
