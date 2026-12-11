package com.batchforge.control;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConcurrencyGateTest {

    @Test
    void blocksWhenLimitReachedAndUnblocksOnRelease() throws Exception {
        ConcurrencyGate gate = new ConcurrencyGate(2, 1, 10);
        gate.acquire();
        gate.acquire();

        AtomicBoolean third = new AtomicBoolean();
        CountDownLatch acquired = new CountDownLatch(1);
        Thread t = new Thread(() -> {
            try {
                gate.acquire();
                third.set(true);
                acquired.countDown();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        t.start();

        assertThat(acquired.await(150, TimeUnit.MILLISECONDS)).isFalse();
        assertThat(third).isFalse();

        gate.release();
        assertThat(acquired.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(gate.inFlight()).isEqualTo(2);
    }

    @Test
    void raisingTheLimitWakesWaiters() throws Exception {
        ConcurrencyGate gate = new ConcurrencyGate(1, 1, 10);
        gate.acquire();
        CountDownLatch acquired = new CountDownLatch(1);
        Thread t = new Thread(() -> {
            try {
                gate.acquire();
                acquired.countDown();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        t.start();
        assertThat(acquired.await(100, TimeUnit.MILLISECONDS)).isFalse();

        gate.setLimit(2);
        assertThat(acquired.await(2, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void loweringTheLimitDoesNotEvictInFlightRequests() throws Exception {
        ConcurrencyGate gate = new ConcurrencyGate(4, 1, 10);
        for (int i = 0; i < 4; i++) {
            gate.acquire();
        }
        gate.setLimit(2);
        assertThat(gate.inFlight()).isEqualTo(4);
        gate.release();
        gate.release();
        gate.release();
        // Now 1 in flight, limit 2: one more may enter.
        gate.acquire();
        assertThat(gate.inFlight()).isEqualTo(2);
    }

    @Test
    void limitIsClampedToBounds() {
        ConcurrencyGate gate = new ConcurrencyGate(50, 1, 20);
        assertThat(gate.limit()).isEqualTo(20);
        assertThat(gate.setLimit(0)).isEqualTo(1);
        assertThat(gate.setLimit(100)).isEqualTo(20);
    }

    @Test
    void pauseBlocksNewAcquisitionsUntilItExpires() throws Exception {
        ConcurrencyGate gate = new ConcurrencyGate(4, 1, 10);
        gate.pauseFor(300);
        CountDownLatch acquired = new CountDownLatch(1);
        long start = System.nanoTime();
        Thread t = new Thread(() -> {
            try {
                gate.acquire();
                acquired.countDown();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        t.start();

        assertThat(acquired.await(150, TimeUnit.MILLISECONDS)).isFalse();
        assertThat(acquired.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isGreaterThanOrEqualTo(290);
    }

    @Test
    void clearPauseReleasesWaitersImmediately() throws Exception {
        ConcurrencyGate gate = new ConcurrencyGate(4, 1, 10);
        gate.pauseFor(60_000);
        CountDownLatch acquired = new CountDownLatch(1);
        Thread t = new Thread(() -> {
            try {
                gate.acquire();
                acquired.countDown();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        t.start();
        assertThat(acquired.await(100, TimeUnit.MILLISECONDS)).isFalse();

        gate.clearPause();
        assertThat(acquired.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(gate.pausedRemainingMs()).isZero();
    }

    @Test
    void releaseWithoutAcquireIsABug() {
        ConcurrencyGate gate = new ConcurrencyGate(1, 1, 1);
        assertThatThrownBy(gate::release).isInstanceOf(IllegalStateException.class);
    }
}
