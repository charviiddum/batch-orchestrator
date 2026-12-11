package com.batchforge.job;

/**
 * QUEUED -> RUNNING -> COMPLETED | COMPLETED_WITH_ERRORS
 * RUNNING <-> PAUSED (manual), RUNNING -> PAUSED_BUDGET -> RUNNING (after a budget increase)
 * FAILED is reserved for unrecoverable job-level errors.
 */
public enum JobStatus {
    QUEUED,
    RUNNING,
    PAUSED,
    PAUSED_BUDGET,
    COMPLETED,
    COMPLETED_WITH_ERRORS,
    FAILED;

    public boolean isTerminal() {
        return this == COMPLETED || this == COMPLETED_WITH_ERRORS || this == FAILED;
    }
}
