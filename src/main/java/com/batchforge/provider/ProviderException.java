package com.batchforge.provider;

public class ProviderException extends RuntimeException {

    private final ProviderErrorType type;
    private final Integer httpStatus;
    private final Long retryAfterMs;

    public ProviderException(ProviderErrorType type, Integer httpStatus, Long retryAfterMs, String message) {
        super(message);
        this.type = type;
        this.httpStatus = httpStatus;
        this.retryAfterMs = retryAfterMs;
    }

    public ProviderException(ProviderErrorType type, Integer httpStatus, String message, Throwable cause) {
        super(message, cause);
        this.type = type;
        this.httpStatus = httpStatus;
        this.retryAfterMs = null;
    }

    public ProviderErrorType type() {
        return type;
    }

    /** May be null when no HTTP response was received. */
    public Integer httpStatus() {
        return httpStatus;
    }

    /** Provider-supplied Retry-After in milliseconds, or null. */
    public Long retryAfterMs() {
        return retryAfterMs;
    }
}
