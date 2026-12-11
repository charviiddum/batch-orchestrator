package com.batchforge.task;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import com.batchforge.control.BudgetService;
import com.batchforge.control.CostCalculator;
import com.batchforge.job.JobRepository;
import com.batchforge.provider.LlmResponse;
import com.batchforge.reliability.FailureCategory;
import com.batchforge.reliability.ResultCacheRepository;
import com.batchforge.reliability.RetryService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Records the outcome of a provider call. Each method is one transaction that first re-acquires the task
 * row with the worker's fencing token; if ownership was lost (lease expired and was reclaimed), nothing
 * about the task is changed.
 */
@Service
public class TaskCompletionService {

    private static final Logger log = LoggerFactory.getLogger(TaskCompletionService.class);

    public enum Result { COMMITTED, LEASE_LOST }

    private final TransactionTemplate tx;
    private final TaskRepository tasks;
    private final TaskResultRepository results;
    private final JobRepository jobs;
    private final ResultCacheRepository cache;
    private final BudgetService budget;
    private final CostCalculator costs;
    private final RetryService retry;
    private final ObjectMapper mapper;

    public TaskCompletionService(TransactionTemplate tx, TaskRepository tasks, TaskResultRepository results,
                                 JobRepository jobs, ResultCacheRepository cache, BudgetService budget,
                                 CostCalculator costs, RetryService retry, ObjectMapper mapper) {
        this.tx = tx;
        this.tasks = tasks;
        this.results = results;
        this.jobs = jobs;
        this.cache = cache;
        this.budget = budget;
        this.costs = costs;
        this.retry = retry;
        this.mapper = mapper;
    }

    public Result succeed(ClaimedTask t, LlmResponse response, long latencyMs) {
        BigDecimal cost = costs.actualCost(t.model(), response.inputTokens(), response.outputTokens());
        String resultJson = resultJson(t, response);

        return tx.execute(status -> {
            Optional<BigDecimal> reserved = tasks.lockOwned(t.taskId(), t.workerId(), t.leaseVersion());

            // The provider call succeeded and was paid for, so the output is valid for this request key even if
            // we lost the lease. Caching it lets the retry of this task be served without paying again.
            if (t.cacheEnabled()) {
                cache.insertIfAbsent(t.idempotencyKey(), resultJson, response.inputTokens(),
                        response.outputTokens(), cost);
            }

            if (reserved.isEmpty()) {
                // The reaper already released this attempt's reservation and charged it as spend
                // (worst case >= actual cost), so no budget change here.
                log.warn("Task {} attempt {} finished after its lease was lost; result not committed",
                        t.taskId(), t.attemptNo());
                tasks.finishAttempt(t.taskId(), t.leaseVersion(), "LEASE_LOST", 200, latencyMs,
                        "completed after lease was lost");
                return Result.LEASE_LOST;
            }

            results.insert(t.taskId(), resultJson, response.inputTokens(), response.outputTokens(), cost,
                    response.requestId(), false);
            tasks.markSucceeded(t.taskId(), response.requestId());
            budget.settle(t.jobId(), reserved.get(), cost);
            jobs.incrementCompleted(t.jobId());
            tasks.finishAttempt(t.taskId(), t.leaseVersion(), "SUCCEEDED", 200, latencyMs, null);
            jobs.finalizeIfDone(t.jobId());
            return Result.COMMITTED;
        });
    }

    /**
     * @param httpStatus   provider HTTP status if one was received
     * @param retryAfterMs provider Retry-After, honoured for rate limiting
     */
    public Result fail(ClaimedTask t, FailureCategory category, String error, Integer httpStatus,
                       Long retryAfterMs, long latencyMs) {
        return tx.execute(status -> {
            Optional<BigDecimal> reserved = tasks.lockOwned(t.taskId(), t.workerId(), t.leaseVersion());
            if (reserved.isEmpty()) {
                tasks.finishAttempt(t.taskId(), t.leaseVersion(), "LEASE_LOST", httpStatus, latencyMs, error);
                return Result.LEASE_LOST;
            }
            BigDecimal held = reserved.get();
            String outcome;

            switch (category) {
                case RATE_LIMITED -> {
                    // Back-pressure: do not burn an attempt, wait for Retry-After (or backoff), assume no charge.
                    long delay = retry.delayMs(category, t.attemptNo(), retryAfterMs);
                    tasks.markRetryWait(t.taskId(), delay, true, error);
                    budget.settle(t.jobId(), held, BigDecimal.ZERO);
                    outcome = "RATE_LIMITED";
                }
                case TRANSIENT, AMBIGUOUS -> {
                    // A timeout may have been executed and billed by the provider: count the worst case as spent
                    // so the budget cap stays safe. Plain 5xx/connection failures are assumed unbilled.
                    BigDecimal charged = category == FailureCategory.AMBIGUOUS ? held : BigDecimal.ZERO;
                    if (t.attemptNo() >= t.maxAttempts()) {
                        tasks.markDeadLetter(t.taskId(), "retries exhausted: " + error);
                        budget.settle(t.jobId(), held, charged);
                        jobs.incrementFailed(t.jobId());
                        outcome = "DEAD_LETTER";
                    } else {
                        tasks.markRetryWait(t.taskId(), retry.backoffMs(t.attemptNo()), false, error);
                        budget.settle(t.jobId(), held, charged);
                        outcome = category.name();
                    }
                }
                case TERMINAL -> {
                    tasks.markDeadLetter(t.taskId(), error);
                    budget.settle(t.jobId(), held, BigDecimal.ZERO);
                    jobs.incrementFailed(t.jobId());
                    outcome = "TERMINAL";
                }
                default -> throw new IllegalStateException("Unhandled category " + category);
            }

            tasks.finishAttempt(t.taskId(), t.leaseVersion(), outcome, httpStatus, latencyMs, error);
            jobs.finalizeIfDone(t.jobId());
            return Result.COMMITTED;
        });
    }

    private String resultJson(ClaimedTask t, LlmResponse response) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("content", response.content());
        body.put("model", t.model());
        body.put("providerRequestId", response.requestId());
        try {
            return mapper.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
