package com.batchforge.task;

/**
 * PENDING -> RUNNING (claimed)
 * RUNNING -> SUCCEEDED | RETRY_WAIT (retryable error / expired lease) | DEAD_LETTER (terminal / retries exhausted)
 * RETRY_WAIT -> RUNNING once next_attempt_at has passed (claimed directly; no separate promoter job)
 */
public enum TaskStatus {
    PENDING,
    RUNNING,
    RETRY_WAIT,
    SUCCEEDED,
    DEAD_LETTER
}
