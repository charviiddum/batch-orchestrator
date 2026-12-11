package com.batchforge.job;

import java.util.List;
import java.util.UUID;

import com.batchforge.config.WorkerProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodic job-level state reconciliation:
 * <ul>
 *   <li>pause jobs whose remaining tasks no longer fit in the budget (RUNNING -> PAUSED_BUDGET)</li>
 *   <li>finish jobs with no open tasks (safety net; workers normally finalize inline)</li>
 * </ul>
 */
@Component
public class JobReconciler {

    private static final Logger log = LoggerFactory.getLogger(JobReconciler.class);

    private final JobRepository jobs;
    private final WorkerProperties workerProperties;

    public JobReconciler(JobRepository jobs, WorkerProperties workerProperties) {
        this.jobs = jobs;
        this.workerProperties = workerProperties;
    }

    @Scheduled(fixedDelayString = "${batchforge.worker.reconcile-interval-ms}")
    public void scheduledReconcile() {
        if (!workerProperties.enabled()) {
            return;
        }
        try {
            reconcile();
        } catch (RuntimeException e) {
            log.error("Job reconciliation failed", e);
        }
    }

    public void reconcile() {
        List<UUID> paused = jobs.pauseBudgetExhausted();
        for (UUID id : paused) {
            log.warn("Job {} paused: remaining tasks exceed the budget", id);
        }
        jobs.finalizeAllDone();
    }
}
