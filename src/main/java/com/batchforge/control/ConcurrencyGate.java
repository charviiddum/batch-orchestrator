package com.batchforge.control;

import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A resizable semaphore that caps how many provider requests are in flight.
 *
 * <p>The worker pool has a fixed number of threads (the maximum); each thread must pass this gate
 * before claiming a task. Lowering the limit never interrupts in-flight requests: new acquisitions
 * simply block until the in-flight count drops below the new limit. This avoids resizing a
 * ThreadPoolExecutor at runtime, which does not affect already-running loops.
 */
public class ConcurrencyGate {

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final int minLimit;
    private final int maxLimit;
    private int limit;
    private int inFlight;

    public ConcurrencyGate(int initialLimit, int minLimit, int maxLimit) {
        if (minLimit < 1 || maxLimit < minLimit) {
            throw new IllegalArgumentException("invalid bounds " + minLimit + ".." + maxLimit);
        }
        this.minLimit = minLimit;
        this.maxLimit = maxLimit;
        this.limit = clamp(initialLimit);
    }

    public void acquire() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            while (inFlight >= limit) {
                changed.await();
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
