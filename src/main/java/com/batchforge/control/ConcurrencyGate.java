package com.batchforge.control;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * A resizable semaphore that caps how many provider requests are in flight, plus a provider-wide pause.
 *
 * <p>The worker pool has a fixed number of threads (the maximum); each thread must pass this gate
 * before claiming a task. Lowering the limit never interrupts in-flight requests: new acquisitions
 * simply block until the in-flight count drops below the new limit. This avoids resizing a
 * ThreadPoolExecutor at runtime, which does not affect already-running loops.
 *
 * <p>{@link #pauseFor(long)} blocks every new acquisition until a deadline (used to honour a provider's
 * Retry-After for the whole client, not just for the one request that received the 429).
 */
public class ConcurrencyGate {

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final LongSupplier nanoClock;
    private final int minLimit;
    private final int maxLimit;
    private int limit;
    private int inFlight;
    private long pausedUntilNanos;
    private long pauseCount;

    public ConcurrencyGate(int initialLimit, int minLimit, int maxLimit) {
        this(initialLimit, minLimit, maxLimit, System::nanoTime);
    }

    public ConcurrencyGate(int initialLimit, int minLimit, int maxLimit, LongSupplier nanoClock) {
        if (minLimit < 1 || maxLimit < minLimit) {
            throw new IllegalArgumentException("invalid bounds " + minLimit + ".." + maxLimit);
        }
        this.minLimit = minLimit;
        this.maxLimit = maxLimit;
        this.limit = clamp(initialLimit);
        this.nanoClock = nanoClock;
        this.pausedUntilNanos = nanoClock.getAsLong();
    }

    public void acquire() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            while (true) {
                long pauseLeft = pausedUntilNanos - nanoClock.getAsLong();
                if (pauseLeft > 0) {
                    changed.awaitNanos(pauseLeft);
                } else if (inFlight >= limit) {
                    changed.await();
                } else {
                    break;
                }
            }
            inFlight++;
        } finally {
            lock.unlock();
        }
    }

    public void release() {
        lock.lock();
        try {
            if (inFlight <= 0) {
                throw new IllegalStateException("release() without matching acquire()");
            }
            inFlight--;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** @return the limit actually applied after clamping to [min, max] */
    public int setLimit(int newLimit) {
        lock.lock();
        try {
            limit = clamp(newLimit);
            changed.signalAll();
            return limit;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Blocks new acquisitions for {@code millis}. Requests already in flight are unaffected. A pause can be
     * extended by a later call but never shortened.
     */
    public void pauseFor(long millis) {
        if (millis <= 0) {
            return;
        }
        lock.lock();
        try {
            long until = nanoClock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(millis);
            if (until - pausedUntilNanos > 0) {
                pausedUntilNanos = until;
                pauseCount++;
            }
        } finally {
            lock.unlock();
        }
    }

    /** Blocks while a pause is in effect (used after waiting for a rate token, which may outlast a new pause). */
    public void awaitPauseEnd() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            long left;
            while ((left = pausedUntilNanos - nanoClock.getAsLong()) > 0) {
                changed.awaitNanos(left);
            }
        } finally {
            lock.unlock();
        }
    }

    /** Lifts any pause immediately and zeroes the pause counter (used when the configuration is reset). */
    public void clearPause() {
        lock.lock();
        try {
            pausedUntilNanos = nanoClock.getAsLong();
            pauseCount = 0;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    public long pausedRemainingMs() {
        lock.lock();
        try {
            return Math.max(0, TimeUnit.NANOSECONDS.toMillis(pausedUntilNanos - nanoClock.getAsLong()));
        } finally {
            lock.unlock();
        }
    }

    /** Number of times a pause was started or extended. */
    public long pauseCount() {
        lock.lock();
        try {
            return pauseCount;
        } finally {
            lock.unlock();
        }
    }

    public int limit() {
        lock.lock();
        try {
            return limit;
        } finally {
            lock.unlock();
        }
    }

    public int inFlight() {
        lock.lock();
        try {
            return inFlight;
        } finally {
            lock.unlock();
        }
    }

    public int minLimit() {
        return minLimit;
    }

    public int maxLimit() {
        return maxLimit;
    }

    private int clamp(int value) {
        return Math.max(minLimit, Math.min(maxLimit, value));
    }
}
