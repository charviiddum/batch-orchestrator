package com.batchforge.task;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.batchforge.config.WorkerProperties;
import com.batchforge.control.BudgetService;
import com.batchforge.job.JobRepository;
import com.batchforge.reliability.RetryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Lease reaper. A RUNNING task whose lease expired belongs to a worker that crashed, hung or lost its
 * database connection. The task goes back to RETRY_WAIT (or DEAD_LETTER if out of attempts).
 *
 * <p>An expired lease does NOT prove the provider call failed: the call may have completed and been billed.
 * We therefore charge the attempt's full reservation (its worst-case cost) as spend. That can over-count
 * when the worker died before calling the provider, but it never lets the budget cap be exceeded.
 *
 * <p>Each task is recovered in its own transaction, so multiple reapers (one per instance) cannot deadlock.
 */
@Service
public class TaskRecoveryService {

    private static final Logger log = LoggerFactory.getLogger(TaskRecoveryService.class);
    private static final int BATCH = 100;

    private final TransactionTemplate tx;
    private final TaskRepository tasks;
    private final JobRepository jobs;
    private final BudgetService budget;
    private final RetryService retry;
    private final WorkerProperties workerProperties;

    public TaskRecoveryService(TransactionTemplate tx, TaskRepository tasks, JobRepository jobs,
                               BudgetService budget, RetryService retry, WorkerProperties workerProperties) {
        this.tx = tx;
        this.tasks = tasks;
        this.jobs = jobs;
        this.budget = budget;
        this.retry = retry;
        this.workerProperties = workerProperties;
    }

    @Scheduled(fixedDelayString = "${batchforge.worker.reaper-interval-ms}")
    public void scheduledReap() {
        if (!workerProperties.enabled()) {
            return;
        }
        try {
            int recovered = recoverExpiredLeases();
            if (recovered > 0) {
                log.info("Recovered {} task(s) with expired leases", recovered);
            }
        } catch (RuntimeException e) {
            log.error("Lease recovery failed", e);
        }
    }

    /** @return number of tasks recovered */
    public int recoverExpiredLeases() {
        int recovered = 0;
        List<UUID> ids = tasks.findExpiredLeaseIds(BATCH);
        for (UUID id : ids) {
            Boolean done = tx.execute(status -> recoverOne(id));
            if (Boolean.TRUE.equals(done)) {
                recovered++;
            }
        }
        return recovered;
    }

    private boolean recoverOne(UUID taskId) {
        Optional<TaskRepository.ExpiredTask> locked = tasks.lockExpired(taskId);
        if (locked.isEmpty()) {
            return false; // finished, renewed or being handled concurrently
        }
        TaskRepository.ExpiredTask t = locked.get();
        String error = "lease expired (owner " + t.leaseOwner() + ", attempt " + t.attemptCount() + ")";

        if (t.attemptCount() >= t.maxAttempts()) {
            tasks.markDeadLetter(t.taskId(), "retries exhausted: " + error);
            budget.settle(t.jobId(), t.reservedCostUsd(), t.reservedCostUsd());
            jobs.incrementFailed(t.jobId());
        } else {
            tasks.markRetryWait(t.taskId(), retry.backoffMs(t.attemptCount()), false, error);
            budget.settle(t.jobId(), t.reservedCostUsd(), t.reservedCostUsd());
        }
        tasks.finishAttempt(t.taskId(), t.leaseVersion(), "LEASE_EXPIRED", null, null, error);
        jobs.finalizeIfDone(t.jobId());
        log.warn("Task {}: {}", t.taskId(), error);
        return true;
    }
}
