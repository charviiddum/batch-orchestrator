package com.batchforge.provider;

public enum ProviderErrorType {
    /** HTTP 429. */
    RATE_LIMITED,
    /** HTTP 5xx, or the connection failed before the request was sent. */
    SERVER_ERROR,
    /** The request may have reached the provider but no response arrived in time. */
    TIMEOUT,
    /** HTTP 400/404/422: the request itself is invalid. */
    BAD_REQUEST,
    /** HTTP 401/403. */
    AUTH,
    UNKNOWN
}
