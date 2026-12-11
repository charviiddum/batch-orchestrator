package com.batchforge.control;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Client-side token bucket that paces provider calls (requests per second). Used by the ADAPTIVE_RATE mode,
 * where the AIMD controller adjusts the rate; disabled (no limit) in the other modes.
 *
 * <p>Why a rate and not only a concurrency limit: under a provider limit of R req/s the sustainable concurrency
 * is about R x latency, often a fraction (5 req/s x 0.24 s = 1.2). An integer in-flight limit can only be 1
 * (too slow) or 2 (rejected); a rate can be 5.0 exactly.
 *
 * <p>The bucket holds at most {@code max(1, rate x burstSeconds)} tokens, so after an idle period the client
 * cannot fire a large burst. Tokens taken for work that did not reach the provider (no task, cache hit) are
 * given back with {@link #refund()}.
 */
public class ClientRateLimiter {

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final LongSupplier nanoClock;
    private final double burstSeconds;
    private boolean enabled;
    private double ratePerSecond;
    private double tokens;
    private long lastRefillNanos;

    public ClientRateLimiter(double burstSeconds) {
        this(burstSeconds, System::nanoTime);
    }

    public ClientRateLimiter(double burstSeconds, LongSupplier nanoClock) {
        this.burstSeconds = burstSeconds;
        this.nanoClock = nanoClock;
        this.lastRefillNanos = nanoClock.getAsLong();
    }

    /** Blocks until a token is available (returns immediately when disabled). */
    public void acquire() throws InterruptedException {
        lock.lockInterruptibly();
        try {
            while (enabled) {
                refill();
                if (tokens >= 1.0) {
                    tokens -= 1.0;
                    return;
                }
                long waitNanos = (long) Math.ceil((1.0 - tokens) / ratePerSecond * 1_000_000_000L);
                changed.awaitNanos(Math.max(1, waitNanos));
            }
        } finally {
            lock.unlock();
        }
    }

    /** Non-blocking variant, used by tests. */
    public boolean tryAcquire() {
        lock.lock();
        try {
            if (!enabled) {
                return true;
            }
            refill();
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    /** Returns a token taken for work that never reached the provider. */
    public void refund() {
        lock.lock();
        try {
            if (enabled) {
                refill();
                tokens = Math.min(capacity(), tokens + 1.0);
                changed.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    /** Enables pacing at {@code ratePerSecond}; the bucket starts with one token. */
    public void enable(double ratePerSecond) {
        lock.lock();
        try {
            requirePositive(ratePerSecond);
            this.enabled = true;
            this.ratePerSecond = ratePerSecond;
            this.tokens = 1.0;
            this.lastRefillNanos = nanoClock.getAsLong();
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    public void disable() {
        lock.lock();
        try {
            enabled = false;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    public void setRate(double newRatePerSecond) {
        lock.lock();
        try {
            requirePositive(newRatePerSecond);
            refill();
            ratePerSecond = newRatePerSecond;
            tokens = Math.min(tokens, capacity());
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    public boolean enabled() {
        lock.lock();
        try {
            return enabled;
        } finally {
            lock.unlock();
        }
    }

    /** Current rate in requests per second, or null when disabled. */
    public Double rate() {
        lock.lock();
        try {
            return enabled ? ratePerSecond : null;
        } finally {
            lock.unlock();
        }
    }

    private void refill() {
        long now = nanoClock.getAsLong();
        double elapsedSeconds = (now - lastRefillNanos) / (double) TimeUnit.SECONDS.toNanos(1);
        tokens = Math.min(capacity(), tokens + elapsedSeconds * ratePerSecond);
        lastRefillNanos = now;
    }

    private double capacity() {
        return Math.max(1.0, ratePerSecond * burstSeconds);
    }

    private static void requirePositive(double rate) {
        if (!(rate > 0) || Double.isInfinite(rate)) {
            throw new IllegalArgumentException("rate must be a positive number, got " + rate);
        }
    }
}
