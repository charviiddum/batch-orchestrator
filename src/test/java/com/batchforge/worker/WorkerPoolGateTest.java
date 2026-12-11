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
