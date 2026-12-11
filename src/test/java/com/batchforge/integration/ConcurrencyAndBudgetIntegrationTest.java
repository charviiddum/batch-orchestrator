package com.batchforge.integration;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.batchforge.job.JobReconciler;
import com.batchforge.provider.LlmResponse;
import com.batchforge.task.ClaimOutcome;
import com.batchforge.task.TaskClaimService;
import com.batchforge.task.TaskCompletionService;
import com.batchforge.task.TaskRecoveryService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ConcurrencyAndBudgetIntegrationTest extends AbstractIntegrationTest {

    private static final int THREADS = 8;

    @Autowired
    TaskClaimService claims;
    @Autowired
    TaskCompletionService completions;
    @Autowired
    TaskRecoveryService recovery;
    @Autowired
    JobReconciler reconciler;

    @Test
    void concurrentWorkersNeverClaimTheSameTask() throws Exception {
        UUID jobId = submit(fixedWidthJsonl(200), "maxConcurrency", "1000");
        ConcurrentLinkedQueue<UUID> claimed = new ConcurrentLinkedQueue<>();

        runConcurrently(worker -> {
            while (claims.claim("w-" + worker) instanceof ClaimOutcome.Claimed c) {
                claimed.add(c.task().taskId());
            }
        });

        assertThat(claimed).hasSize(200);
        assertThat(new HashSet<>(claimed)).hasSize(200);
        assertRunningCounterConsistent(jobId);
        assertThat(countTasks(jobId, "RUNNING")).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT max(lease_version) FROM tasks", Long.class)).isEqualTo(1);
        // Job-level reservation equals the sum of the per-task reservations.
        assertThat(jobMoney(jobId, "reserved_cost_usd"))
                .isEqualByComparingTo(jdbc.queryForObject("SELECT sum(reserved_cost_usd) FROM tasks", BigDecimal.class));
    }

    @Test
    void perJobConcurrencyLimitIsStrictUnderConcurrentClaimers() throws Exception {
        // V1 used a COUNT(*) pre-check and could overshoot (10 running with a limit of 8 was observed).
        UUID jobId = submit(fixedWidthJsonl(100), "maxConcurrency", "3");
        ConcurrentLinkedQueue<UUID> claimed = new ConcurrentLinkedQueue<>();

        runConcurrently(worker -> {
            for (int i = 0; i < 25; i++) {
                if (claims.claim("w-" + worker) instanceof ClaimOutcome.Claimed c) {
                    claimed.add(c.task().taskId());
                }
            }
        });

        assertThat(claimed).hasSize(3);
        assertThat(countTasks(jobId, "RUNNING")).isEqualTo(3);
        assertRunningCounterConsistent(jobId);
    }

    @Test
    void finishingATaskFreesItsConcurrencySlot() throws Exception {
        UUID jobId = submit(fixedWidthJsonl(5), "maxConcurrency", "1");
        ClaimOutcome first = claims.claim("w");
        assertThat(first).isInstanceOf(ClaimOutcome.Claimed.class);
        assertThat(claims.claim("w")).isInstanceOf(ClaimOutcome.None.class);

        completions.succeed(((ClaimOutcome.Claimed) first).task(), new LlmResponse("ok", 1, 1, "r"), 1);

        assertThat(claims.claim("w")).isInstanceOf(ClaimOutcome.Claimed.class);
        assertRunningCounterConsistent(jobId);
    }

    @Test
    void concurrentReservationsNeverOversubscribeTheBudget() throws Exception {
        BigDecimal estimate = perTaskEstimate();
        BigDecimal budget = estimate.multiply(BigDecimal.TEN);
        UUID jobId = submit(fixedWidthJsonl(60), "maxBudgetUsd", budget.toPlainString(), "maxConcurrency", "1000");

        ConcurrentLinkedQueue<UUID> claimed = new ConcurrentLinkedQueue<>();
        runConcurrently(worker -> {
            for (int i = 0; i < 50; i++) {
                if (claims.claim("w-" + worker) instanceof ClaimOutcome.Claimed c) {
                    claimed.add(c.task().taskId());
                }
            }
        });

        // Exactly 10 worst-case reservations fit, no matter how the 8 threads interleave.
        assertThat(claimed).hasSize(10);
        assertThat(jobMoney(jobId, "reserved_cost_usd")).isEqualByComparingTo(budget);
    }

    @Test
    void budgetExhaustionPausesJobAndBudgetIncreaseResumesIt() throws Exception {
        BigDecimal budget = perTaskEstimate().multiply(BigDecimal.valueOf(3));
        UUID jobId = submit(fixedWidthJsonl(20), "maxBudgetUsd", budget.toPlainString());

        drain();
        reconciler.reconcile();

        assertThat(jobStatus(jobId)).isEqualTo("PAUSED_BUDGET");
        // Actual cost is below the worst-case estimate, so a few more than 3 tasks fit, but never all 20.
        assertThat(countTasks(jobId, "SUCCEEDED")).isBetween(3L, 15L);
        assertThat(jobMoney(jobId, "actual_spend_usd")).isLessThanOrEqualTo(budget);
        assertThat(jobMoney(jobId, "reserved_cost_usd")).isEqualByComparingTo("0");

        mvc.perform(post("/api/v1/jobs/{id}/budget", jobId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"maxBudgetUsd\": 10}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RUNNING"));

        drain();
        assertThat(jobStatus(jobId)).isEqualTo("COMPLETED");
        assertThat(countTasks(jobId, "SUCCEEDED")).isEqualTo(20);
    }

    @Test
    void reservationIsReleasedExactlyOnceWhenCompletionRacesTheReaper() throws Exception {
        UUID jobId = submit(fixedWidthJsonl(40), "maxConcurrency", "1000", "cacheEnabled", "false");
        List<ClaimOutcome.Claimed> inFlight = new ArrayList<>();
        while (claims.claim("racer") instanceof ClaimOutcome.Claimed c) {
            inFlight.add(c);
        }
        assertThat(inFlight).hasSize(40);
        jdbc.update("UPDATE tasks SET lease_expires_at = now() - interval '1 second' WHERE status = 'RUNNING'");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> reaper = pool.submit(recovery::recoverExpiredLeases);
            Future<Integer> finisher = pool.submit(() -> {
                int committed = 0;
                for (ClaimOutcome.Claimed c : inFlight) {
                    if (completions.succeed(c.task(), new LlmResponse("x", 1, 1, "r"), 1)
                            == TaskCompletionService.Result.COMMITTED) {
                        committed++;
                    }
                }
                return committed;
            });
            int reaped = reaper.get();
            int committed = finisher.get();
            // Each task had exactly one winner.
            assertThat(reaped + committed).isEqualTo(40);
        } finally {
            pool.shutdownNow();
        }

        assertThat(jobMoney(jobId, "reserved_cost_usd")).isEqualByComparingTo("0");
        assertThat(countTasks(jobId, "RUNNING")).isZero();
        assertRunningCounterConsistent(jobId);
        assertThat(jdbc.queryForObject("SELECT sum(reserved_cost_usd) FROM tasks", BigDecimal.class))
                .isEqualByComparingTo("0");
    }

    // ------------------------------------------------------------------ helpers

    /** Prompts of identical length, so every task has the same worst-case estimate. */
    private static String fixedWidthJsonl(int count) {
        return IntStream.rangeClosed(1, count)
                .mapToObj(i -> String.format("{\"id\":\"%d\",\"prompt\":\"Explain topic %05d\"}", i, i))
                .collect(Collectors.joining("\n"));
    }

    private BigDecimal perTaskEstimate() throws Exception {
        UUID probe = submit(fixedWidthJsonl(1));
        BigDecimal estimate = jdbc.queryForObject("SELECT estimated_cost_usd FROM tasks WHERE job_id = ?",
                BigDecimal.class, probe);
        jdbc.execute("TRUNCATE task_attempts, task_results, result_cache, tasks, jobs CASCADE");
        return estimate;
    }

    @FunctionalInterface
    interface WorkerBody {
        void run(int worker) throws Exception;
    }

    private void runConcurrently(WorkerBody body) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < THREADS; i++) {
                int worker = i;
                Callable<Void> task = () -> {
                    start.await();
                    body.run(worker);
                    return null;
                };
                futures.add(pool.submit(task));
            }
            start.countDown();
            for (Future<Void> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
