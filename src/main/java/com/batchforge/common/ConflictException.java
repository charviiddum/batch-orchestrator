package com.batchforge.common;

/** The request is valid but conflicts with the current state (e.g. resuming a completed job). */
public class ConflictException extends RuntimeException {
    public ConflictException(String message) {
        super(message);
    }
}
