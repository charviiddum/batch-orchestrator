package com.batchforge.reliability;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;

import com.batchforge.provider.ProviderException;
import org.springframework.stereotype.Component;

@Component
public class ErrorClassifier {

    public FailureCategory classify(Throwable error) {
        if (error instanceof ProviderException pe) {
            return switch (pe.type()) {
                case RATE_LIMITED -> FailureCategory.RATE_LIMITED;
                case SERVER_ERROR, UNKNOWN -> FailureCategory.TRANSIENT;
                case TIMEOUT -> FailureCategory.AMBIGUOUS;
                case BAD_REQUEST, AUTH -> FailureCategory.TERMINAL;
            };
        }
        if (error instanceof ConnectException) {
            return FailureCategory.TRANSIENT;
        }
        if (error instanceof HttpTimeoutException || error instanceof SocketTimeoutException) {
            return FailureCategory.AMBIGUOUS;
        }
        // Unknown failures (including bugs in our own code) are retried a bounded number of times.
        return FailureCategory.TRANSIENT;
    }

    public FailureCategory classifyHttpStatus(int status) {
        if (status == 429) {
            return FailureCategory.RATE_LIMITED;
        }
        if (status == 408) {
            return FailureCategory.AMBIGUOUS;
        }
        if (status >= 500) {
            return FailureCategory.TRANSIENT;
        }
        if (status >= 400) {
            return FailureCategory.TERMINAL;
        }
        throw new IllegalArgumentException("Not an error status: " + status);
    }
}
