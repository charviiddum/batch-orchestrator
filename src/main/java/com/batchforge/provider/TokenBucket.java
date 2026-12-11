package com.batchforge.provider;

/**
 * Thread-safe token bucket used by the mock provider to simulate a requests-per-second limit.
 * Capacity equals one second of tokens, so short bursts up to the rate are allowed.
 */
public final class TokenBucket {

    private final double ratePerSecond;
    private final double capacity;
    private final NanoClock clock;
    private double tokens;
    private long lastRefillNanos;

    @FunctionalInterface
    public interface NanoClock {
        long nanoTime();
    }

    public TokenBucket(double ratePerSecond) {
        this(ratePerSecond, System::nanoTime);
    }

    public TokenBucket(double ratePerSecond, NanoClock clock) {
        if (ratePerSecond <= 0) {
            throw new IllegalArgumentException("ratePerSecond must be positive");
        }
        this.ratePerSecond = ratePerSecond;
        this.capacity = Math.max(1.0, ratePerSecond);
        this.clock = clock;
        this.tokens = capacity;
        this.lastRefillNanos = clock.nanoTime();
    }

    public synchronized boolean tryAcquire() {
        long now = clock.nanoTime();
        double elapsedSeconds = (now - lastRefillNanos) / 1_000_000_000.0;
        tokens = Math.min(capacity, tokens + elapsedSeconds * ratePerSecond);
        lastRefillNanos = now;
        if (tokens >= 1.0) {
            tokens -= 1.0;
            return true;
        }
        return false;
    }
}
