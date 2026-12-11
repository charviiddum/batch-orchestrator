package com.batchforge.control;

public enum ConcurrencyMode {
    /** The gate limit stays where it was set; provider signals are ignored. */
    FIXED,
    /** The AIMD controller moves the gate limit in response to 429s and latency. */
    ADAPTIVE
}
