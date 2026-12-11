package com.batchforge.reliability;

public enum FailureCategory {
    /** HTTP 429. Retried after Retry-After; does not consume a retry attempt. */
    RATE_LIMITED,
    /** 5xx / connection refused. Retried with backoff; assumed not billed. */
    TRANSIENT,
    /** Timeout after the request was sent: it may have executed and been billed. Retried with backoff. */
    AMBIGUOUS,
    /** Invalid request. Never retried: goes straight to DEAD_LETTER. */
    TERMINAL
}
