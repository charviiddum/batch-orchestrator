package com.batchforge.common;

import java.time.OffsetDateTime;
import java.util.List;

public record ApiError(String error, String message, List<String> details, OffsetDateTime timestamp) {

    public static ApiError of(String error, String message) {
        return new ApiError(error, message, List.of(), OffsetDateTime.now());
    }

    public static ApiError of(String error, String message, List<String> details) {
        return new ApiError(error, message, details, OffsetDateTime.now());
    }
}
