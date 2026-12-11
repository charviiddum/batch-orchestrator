package com.batchforge.reliability;

import java.net.ConnectException;
import java.net.http.HttpTimeoutException;

import com.batchforge.provider.ProviderErrorType;
import com.batchforge.provider.ProviderException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ErrorClassifierTest {

    private final ErrorClassifier classifier = new ErrorClassifier();

    @Test
    void classifiesProviderErrors() {
        assertThat(classify(ProviderErrorType.RATE_LIMITED, 429)).isEqualTo(FailureCategory.RATE_LIMITED);
        assertThat(classify(ProviderErrorType.SERVER_ERROR, 500)).isEqualTo(FailureCategory.TRANSIENT);
        assertThat(classify(ProviderErrorType.SERVER_ERROR, 503)).isEqualTo(FailureCategory.TRANSIENT);
        assertThat(classify(ProviderErrorType.TIMEOUT, null)).isEqualTo(FailureCategory.AMBIGUOUS);
        assertThat(classify(ProviderErrorType.BAD_REQUEST, 400)).isEqualTo(FailureCategory.TERMINAL);
        assertThat(classify(ProviderErrorType.AUTH, 401)).isEqualTo(FailureCategory.TERMINAL);
    }

    @Test
    void classifiesNetworkExceptions() {
        assertThat(classifier.classify(new ConnectException("refused"))).isEqualTo(FailureCategory.TRANSIENT);
        assertThat(classifier.classify(new HttpTimeoutException("slow"))).isEqualTo(FailureCategory.AMBIGUOUS);
        assertThat(classifier.classify(new IllegalStateException("bug"))).isEqualTo(FailureCategory.TRANSIENT);
    }

    @Test
    void classifiesHttpStatuses() {
        assertThat(classifier.classifyHttpStatus(429)).isEqualTo(FailureCategory.RATE_LIMITED);
        assertThat(classifier.classifyHttpStatus(500)).isEqualTo(FailureCategory.TRANSIENT);
        assertThat(classifier.classifyHttpStatus(503)).isEqualTo(FailureCategory.TRANSIENT);
        assertThat(classifier.classifyHttpStatus(408)).isEqualTo(FailureCategory.AMBIGUOUS);
        assertThat(classifier.classifyHttpStatus(400)).isEqualTo(FailureCategory.TERMINAL);
    }

    private FailureCategory classify(ProviderErrorType type, Integer status) {
        return classifier.classify(new ProviderException(type, status, null, "x"));
    }
}
