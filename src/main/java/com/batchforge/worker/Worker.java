package com.batchforge.worker;

import com.batchforge.control.AdaptiveConcurrencyController;
import com.batchforge.provider.LlmRequest;
import com.batchforge.provider.LlmResponse;
import com.batchforge.provider.ProviderException;
import com.batchforge.provider.ProviderRouter;
import com.batchforge.reliability.ErrorClassifier;
import com.batchforge.reliability.FailureCategory;
import com.batchforge.task.ClaimOutcome;
import com.batchforge.task.ClaimedTask;
import com.batchforge.task.TaskClaimService;
import com.batchforge.task.TaskCompletionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * One unit of work: claim -> (cache hit | call provider) -> record outcome.
 * Stateless and thread-safe; the WorkerPool calls it from many threads.
 */
@Component
public class Worker {

    private static final Logger log = LoggerFactory.getLogger(Worker.class);

    private final TaskClaimService claims;
    private final TaskCompletionService completions;
    private final ProviderRouter providers;
    private final ErrorClassifier classifier;
    private final WorkerHeartbeat heartbeat;
    private final AdaptiveConcurrencyController concurrency;

    public Worker(TaskClaimService claims, TaskCompletionService completions, ProviderRouter providers,
                  ErrorClassifier classifier, WorkerHeartbeat heartbeat, AdaptiveConcurrencyController concurrency) {
        this.claims = claims;
        this.completions = completions;
        this.providers = providers;
        this.classifier = classifier;
        this.heartbeat = heartbeat;
        this.concurrency = concurrency;
    }

    /** What one {@link #processNextDetailed} call did. */
    public enum WorkResult {
        /** Nothing was eligible; the caller should back off. */
        NONE,
        /** A task was completed from the result cache; no provider call was made. */
        CACHE_HIT,
        /** A provider call was made (whatever its outcome). */
        PROVIDER_CALL
    }

    /**
     * Processes at most one task.
     *
     * @return false if no task was available (caller should back off)
     */
    public boolean processNext(String workerId) {
        return processNextDetailed(workerId) != WorkResult.NONE;
    }

    public WorkResult processNextDetailed(String workerId) {
        ClaimOutcome outcome = claims.claim(workerId);
        return switch (outcome) {
            case ClaimOutcome.None none -> WorkResult.NONE;
            case ClaimOutcome.CacheHit hit -> WorkResult.CACHE_HIT;
            case ClaimOutcome.Claimed claimed -> {
                execute(claimed.task());
                yield WorkResult.PROVIDER_CALL;
            }
        };
    }

    void execute(ClaimedTask task) {
        heartbeat.register(task);
        long start = System.nanoTime();
        try {
            LlmRequest request = new LlmRequest(task.model(), task.prompt(), task.maxOutputTokens(),
                    task.temperature(), task.idempotencyKey(), task.attemptNo());
            LlmResponse response;
            try {
                response = providers.forModel(task.model()).generate(request);
            } catch (ProviderException e) {
                long latency = elapsedMs(start);
                FailureCategory category = classifier.classify(e);
                if (category == FailureCategory.RATE_LIMITED) {
                    concurrency.onRateLimited(e.retryAfterMs());
                } else {
                    concurrency.onProviderError();
                }
                completions.fail(task, category, e.getMessage(), e.httpStatus(), e.retryAfterMs(), latency);
                return;
            } catch (RuntimeException e) {
                log.error("Unexpected error calling provider for task {}", task.taskId(), e);
                completions.fail(task, classifier.classify(e), e.toString(), null, null, elapsedMs(start));
                return;
            }
            long latency = elapsedMs(start);
            concurrency.onSuccess(latency);
            completions.succeed(task, response, latency);
        } finally {
            // Completion failures (e.g. database down) propagate to the pool loop; the lease then
            // expires and the reaper recovers the task.
            heartbeat.unregister(task);
        }
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
