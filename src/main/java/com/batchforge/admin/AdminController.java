package com.batchforge.admin;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.batchforge.common.ValidationException;
import com.batchforge.config.MockProviderProperties;
import com.batchforge.config.RetryProperties;
import com.batchforge.control.AdaptiveConcurrencyController;
import com.batchforge.control.ConcurrencyMode;
import com.batchforge.control.DecreaseRounding;
import com.batchforge.provider.MockLlmProvider;
import com.batchforge.reliability.RetryService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Runtime controls used by experiments and benchmarks: concurrency mode, retry strategy and mock-provider
 * behaviour, all switchable without a restart. Instance-local (each instance has its own controller).
 * Disable with {@code batchforge.admin.enabled=false}; there is no authentication, so never expose it publicly.
 */
@RestController
@RequestMapping("/api/v1/admin")
@ConditionalOnProperty(prefix = "batchforge.admin", name = "enabled", havingValue = "true", matchIfMissing = true)
public class AdminController {

    /**
     * @param limit       FIXED: in-flight limit; ADAPTIVE: starting limit; ADAPTIVE_RATE: in-flight cap
     * @param rate        ADAPTIVE_RATE: starting rate in requests/second (restarts slow start)
     */
    public record ConcurrencyUpdate(ConcurrencyMode mode, Integer limit, DecreaseRounding decreaseRounding,
                                    Boolean pauseOnRetryAfter, Double rate, Long latencyThresholdMs) {
    }

    private final AdaptiveConcurrencyController concurrency;
    private final RetryService retry;
    private final MockLlmProvider mock;

    public AdminController(AdaptiveConcurrencyController concurrency, RetryService retry, MockLlmProvider mock) {
        this.concurrency = concurrency;
        this.retry = retry;
        this.mock = mock;
    }

    @GetMapping("/concurrency")
    public AdaptiveConcurrencyController.Snapshot concurrency() {
        return concurrency.snapshot();
    }

    @PutMapping("/concurrency")
    public AdaptiveConcurrencyController.Snapshot setConcurrency(@RequestBody ConcurrencyUpdate update) {
        if (update.mode() == null) {
            throw new ValidationException("mode is required (FIXED or ADAPTIVE)");
        }
        if (update.limit() != null && update.limit() < 1) {
            throw new ValidationException("limit must be >= 1");
        }
        if (update.rate() != null && !(update.rate() > 0)) {
            throw new ValidationException("rate must be > 0");
        }
        if (update.latencyThresholdMs() != null && update.latencyThresholdMs() < 1) {
            throw new ValidationException("latencyThresholdMs must be >= 1");
        }
        concurrency.configure(update.mode(), update.limit(), update.decreaseRounding(), update.pauseOnRetryAfter(),
                update.rate(), update.latencyThresholdMs());
        return concurrency.snapshot();
    }

    @GetMapping("/retry")
    public RetryProperties retry() {
        return retry.settings();
    }

    @PutMapping("/retry")
    public RetryProperties setRetry(@RequestBody RetryProperties settings) {
        try {
            retry.configure(settings);
        } catch (IllegalArgumentException e) {
            throw new ValidationException(e.getMessage());
        }
        return retry.settings();
    }

    @GetMapping("/mock-provider")
    public MockProviderProperties mockProvider() {
        return mock.settings();
    }

    @PutMapping("/mock-provider")
    public MockProviderProperties setMockProvider(@RequestBody MockProviderProperties settings) {
        List<String> errors = new ArrayList<>();
        checkRate(errors, "transientErrorRate", settings.transientErrorRate());
        checkRate(errors, "timeoutRate", settings.timeoutRate());
        checkRate(errors, "permanentErrorRate", settings.permanentErrorRate());
        if (settings.transientErrorRate() + settings.timeoutRate() + settings.permanentErrorRate() > 1.0) {
            errors.add("error rates must sum to <= 1");
        }
        if (settings.latencyMeanMs() < 0 || settings.latencyJitterMs() < 0 || settings.timeoutMs() < 0
                || settings.retryAfterMs() < 0 || settings.rateLimitPerSecond() < 0) {
            errors.add("latencies, timeouts, retryAfterMs and rateLimitPerSecond must be >= 0");
        }
        if (!errors.isEmpty()) {
            throw new ValidationException("Invalid mock provider settings", errors);
        }
        mock.configure(settings);
        return mock.settings();
    }

    /** Restores concurrency, retry and mock-provider settings from application.yml. */
    @PostMapping("/reset")
    public Map<String, Object> reset() {
        concurrency.reset();
        retry.reset();
        mock.reset();
        return Map.of("concurrency", concurrency.snapshot(), "retry", retry.settings(),
                "mockProvider", mock.settings());
    }

    private static void checkRate(List<String> errors, String name, double value) {
        if (value < 0 || value > 1) {
            errors.add(name + " must be between 0 and 1");
        }
    }
}
