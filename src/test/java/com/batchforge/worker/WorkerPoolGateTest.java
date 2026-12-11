package com.batchforge.worker;

import java.util.concurrent.atomic.AtomicInteger;

import com.batchforge.config.WorkerProperties;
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
        when(worker.processNext(anyString())).thenAnswer(invocation -> {
            int now = current.incrementAndGet();
            peak.accumulateAndGet(now, Math::max);
            Thread.sleep(5);
            current.decrementAndGet();
            return true;
        });

        ConcurrencyGate gate = new ConcurrencyGate(3, 1, 12);
        WorkerProperties props = new WorkerProperties(true, 12, 3, 10, 30, 10, 5000, 2000);
        WorkerPool pool = new WorkerPool(worker, gate, new WorkerId(), props);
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
}
