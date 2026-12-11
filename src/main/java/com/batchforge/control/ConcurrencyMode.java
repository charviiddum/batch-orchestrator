package com.batchforge.control;

public enum ConcurrencyMode {
    /** The gate limit stays where it was set; provider signals are ignored (Retry-After pauses still apply). */
    FIXED,
    /** AIMD on the number of requests in flight (an integer). */
    ADAPTIVE,
    /**
     * AIMD on the request RATE (requests/second, a real number), with slow start and a measured decrease.
     * The in-flight limit stays at its maximum and only bounds concurrency; pacing is done by
     * {@link ClientRateLimiter}.
     */
    ADAPTIVE_RATE
}
