package com.batchforge.task;

import java.math.BigDecimal;
import java.util.Optional;

import com.batchforge.config.WorkerProperties;
import com.batchforge.control.BudgetService;
import com.batchforge.job.JobRepository;
import com.batchforge.reliability.ResultCacheRepository;
import com.batchforge.reliability.ResultCacheRepository.CachedResult;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Claims one task in a single short transaction:
 * <ol>
 *   <li>lock the next eligible task ({@code FOR UPDATE SKIP LOCKED})</li>
 *   <li>if an identical request is cached, complete the task from the cache (no reservation, no provider call)</li>
 *   <li>otherwise atomically reserve its worst-case cost on the job; if that fails, roll back (task untouched)</li>
 *   <li>lease the task to this worker and log the attempt</li>
 * </ol>
 * The provider is never called while this transaction is open.
 */
@Service
public class TaskClaimService {

    private final TransactionTemplate tx;
    private final TaskRepository tasks;
    private final TaskResultRepository results;
    private final JobRepository jobs;
    private final ResultCacheRepository cache;
    private final BudgetService budget;
    private final WorkerProperties workerProperties;

    public TaskClaimService(TransactionTemplate tx, TaskRepository tasks, TaskResultRepository results,
                            JobRepository jobs, ResultCacheRepository cache, BudgetService budget,
                            WorkerProperties workerProperties) {
        this.tx = tx;
        this.tasks = tasks;
        this.results = results;
        this.jobs = jobs;
        this.cache = cache;
        this.budget = budget;
        this.workerProperties = workerProperties;
    }

    public ClaimOutcome claim(String workerId) {
        return tx.execute(status -> {
            Optional<TaskRepository.Candidate> next = tasks.lockNextEligible();
            if (next.isEmpty()) {
                return ClaimOutcome.NONE;
            }
            TaskRepository.Candidate c = next.get();

            if (c.cacheEnabled()) {
                Optional<CachedResult> hit = cache.find(c.idempotencyKey());
                if (hit.isPresent()) {
                    CachedResult r = hit.get();
                    // Cached results cost nothing now; the original spend was recorded on the original job.
                    results.insert(c.taskId(), r.resultJson(), r.inputTokens(), r.outputTokens(),
                            BigDecimal.ZERO, null, true);
                    tasks.markSucceededFromCache(c.taskId());
                    jobs.incrementCompleted(c.jobId());
                    jobs.finalizeIfDone(c.jobId());
                    return new ClaimOutcome.CacheHit(c.taskId());
                }
            }

            if (!budget.reserve(c.jobId(), c.estimatedCostUsd())) {
                // Lost a race for the last bit of budget (or the job was paused concurrently).
                status.setRollbackOnly();
                return ClaimOutcome.NONE;
            }

            TaskRepository.Lease lease = tasks.markClaimed(c.taskId(), workerId,
                    workerProperties.leaseSeconds(), c.estimatedCostUsd());
            tasks.insertAttempt(c.taskId(), c.jobId(), lease.attemptNo(), lease.leaseVersion(), workerId);

            return new ClaimOutcome.Claimed(new ClaimedTask(
                    c.taskId(), c.jobId(), workerId, lease.leaseVersion(), lease.attemptNo(), c.maxAttempts(),
                    c.model(), c.prompt(), c.maxOutputTokens(), c.temperature().doubleValue(),
                    c.idempotencyKey(), c.cacheEnabled(), c.estimatedCostUsd()));
        });
    }
}
