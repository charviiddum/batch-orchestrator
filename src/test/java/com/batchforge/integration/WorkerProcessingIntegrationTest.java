package com.batchforge.integration;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import com.batchforge.provider.LlmResponse;
import com.batchforge.task.ClaimOutcome;
import com.batchforge.task.ClaimedTask;
import com.batchforge.task.TaskClaimService;
import com.batchforge.task.TaskCompletionService;
import com.batchforge.task.TaskRecoveryService;
import com.batchforge.task.TaskRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Worker execution, retries, dead-lettering, caching and crash recovery against real PostgreSQL. */
class WorkerProcessingIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    TaskClaimService claims;
    @Autowired
    TaskCompletionService completions;
    @Autowired
    TaskRecoveryService recovery;
    @Autowired
    TaskRepository taskRepository;

    @Test
    void processesAllTasksAndCompletesJob() throws Exception {
        UUID jobId = submit(jsonl(100));

        assertThat(drain()).isEqualTo(100);

        assertThat(jobStatus(jobId)).isEqualTo("COMPLETED");
        assertThat(countTasks(jobId, "SUCCEEDED")).isEqualTo(100);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_results", Long.class)).isEqualTo(100);
        assertCountersConsistent(jobId);
        assertThat(jobMoney(jobId, "reserved_cost_usd")).isEqualByComparingTo("0");
        assertThat(jobMoney(jobId, "actual_spend_usd"))
                .isEqualByComparingTo(jdbc.queryForObject("SELECT sum(actual_cost_usd) FROM task_results",
                        BigDecimal.class));

        mvc.perform(get("/api/v1/jobs/{id}/results", jobId).param("size", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(100))
                .andExpect(jsonPath("$.items[0].externalId").value("1"))
                .andExpect(jsonPath("$.items[0].fromCache").value(false));
        mvc.perform(get("/api/v1/jobs/{id}", jobId))
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.progressPercentage").value(100.0));
    }

    @Test
    void transientErrorsAreRetriedUntilSuccess() throws Exception {
        mockProvider.configure(mock(0.3, 0, 0, 0));
        UUID jobId = submit(jsonl(50), "maxAttempts", "10");

        drain();

        // P(one task fails 10 times at 30%) = 0.3^10 ~ 6e-6; outcomes are deterministic for a fixed seed anyway.
        assertThat(countTasks(jobId, "SUCCEEDED")).isEqualTo(50);
        assertThat(jobStatus(jobId)).isEqualTo("COMPLETED");
        long retries = jdbc.queryForObject(
                "SELECT count(*) FROM task_attempts WHERE job_id = ? AND outcome = 'TRANSIENT'", Long.class, jobId);
        assertThat(retries).isPositive();
        // 5xx failures are assumed unbilled: spend equals recorded result cost exactly.
        assertThat(jobMoney(jobId, "actual_spend_usd"))
                .isEqualByComparingTo(jdbc.queryForObject("SELECT sum(actual_cost_usd) FROM task_results",
                        BigDecimal.class));
        assertCountersConsistent(jobId);
    }

    @Test
    void retriesAreExhaustedIntoDeadLetter() throws Exception {
        mockProvider.configure(mock(1.0, 0, 0, 0));
        UUID jobId = submit(jsonl(5), "maxAttempts", "3");

        drain();

        assertThat(countTasks(jobId, "DEAD_LETTER")).isEqualTo(5);
        assertThat(jobStatus(jobId)).isEqualTo("COMPLETED_WITH_ERRORS");
        assertThat(jdbc.queryForObject("SELECT min(attempt_count) FROM tasks WHERE job_id = ?", Integer.class, jobId))
                .isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_attempts WHERE job_id = ?", Long.class, jobId))
                .isEqualTo(15);
        assertThat(jdbc.queryForList("SELECT last_error FROM tasks WHERE job_id = ?", String.class, jobId))
                .allMatch(e -> e.startsWith("retries exhausted"));
        assertThat(jobMoney(jobId, "reserved_cost_usd")).isEqualByComparingTo("0");
        assertCountersConsistent(jobId);
    }

    @Test
    void poisonInputsGoStraightToDeadLetter() throws Exception {
        String data = """
                {"id":"1","prompt":"fine"}
                {"id":"2","prompt":"this is __POISON__"}
                {"id":"3","prompt":"also fine"}
                """;
        UUID jobId = submit(data);

        drain();

        assertThat(countTasks(jobId, "SUCCEEDED")).isEqualTo(2);
        assertThat(countTasks(jobId, "DEAD_LETTER")).isEqualTo(1);
        // Terminal errors are not retried.
        assertThat(jdbc.queryForObject(
                "SELECT attempt_count FROM tasks WHERE job_id = ? AND status = 'DEAD_LETTER'", Integer.class, jobId))
                .isEqualTo(1);
        assertThat(jobStatus(jobId)).isEqualTo("COMPLETED_WITH_ERRORS");
        mvc.perform(get("/api/v1/jobs/{id}", jobId))
                .andExpect(jsonPath("$.completedTasks").value(2))
                .andExpect(jsonPath("$.failedTasks").value(1));
    }

    @Test
    void resultsExportAsJsonlInInputOrderIncludingFailures() throws Exception {
        String data = """
                {"id":"a","prompt":"first"}
                {"id":"b","prompt":"this is __POISON__"}
                {"id":"c","prompt":"third"}
                """;
        UUID jobId = submit(data);
        drain();

        String body = mvc.perform(get("/api/v1/jobs/{id}/results.jsonl", jobId))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                        .string("Content-Disposition", org.hamcrest.Matchers.containsString(".jsonl")))
                .andReturn().getResponse().getContentAsString();

        List<String> lines = body.lines().toList();
        assertThat(lines).hasSize(3);
        var first = mapper.readTree(lines.get(0));
        var poison = mapper.readTree(lines.get(1));
        assertThat(first.get("id").asText()).isEqualTo("a");
        assertThat(first.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(first.get("output").asText()).contains("first");
        assertThat(first.get("error").isNull()).isTrue();
        assertThat(first.get("usage").get("outputTokens").asInt()).isPositive();
        assertThat(first.get("input").get("prompt").asText()).isEqualTo("first");
        assertThat(poison.get("id").asText()).isEqualTo("b");
        assertThat(poison.get("status").asText()).isEqualTo("DEAD_LETTER");
        assertThat(poison.get("output").isNull()).isTrue();
        assertThat(poison.get("error").asText()).contains("invalid prompt");
        assertThat(mapper.readTree(lines.get(2)).get("line").asInt()).isEqualTo(3);

        mvc.perform(get("/api/v1/jobs/{id}/results.jsonl", UUID.randomUUID())).andExpect(status().isNotFound());
    }

    @Test
    void rateLimitedAttemptsDoNotConsumeRetries() throws Exception {
        UUID jobId = submit(jsonl(1), "maxAttempts", "1");
        ClaimedTask task = claimOne();

        completions.fail(task, com.batchforge.reliability.FailureCategory.RATE_LIMITED, "HTTP 429", 429, 1L, 5);

        assertThat(jdbc.queryForMap("SELECT status, attempt_count FROM tasks WHERE id = ?", task.taskId()))
                .containsEntry("status", "RETRY_WAIT")
                .containsEntry("attempt_count", 0);
        Thread.sleep(10);
        drain();
        assertThat(countTasks(jobId, "SUCCEEDED")).isEqualTo(1);
    }

    @Test
    void resubmittingIdenticalJobIsServedFromCache() throws Exception {
        UUID first = submit(jsonl(20));
        drain();
        BigDecimal firstSpend = jobMoney(first, "actual_spend_usd");
        long providerCalls = jdbc.queryForObject("SELECT count(*) FROM task_attempts", Long.class);

        UUID second = submit(jsonl(20));
        drain();

        assertThat(jobStatus(second)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM task_results r JOIN tasks t ON t.id = r.task_id "
                        + "WHERE t.job_id = ? AND r.from_cache", Long.class, second)).isEqualTo(20);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_attempts", Long.class)).isEqualTo(providerCalls);
        assertThat(jobMoney(second, "actual_spend_usd")).isEqualByComparingTo("0");
        assertThat(firstSpend).isPositive();
        assertCountersConsistent(second);
    }

    @Test
    void cacheCanBeDisabledPerJob() throws Exception {
        submit(jsonl(5));
        drain();
        UUID second = submit(jsonl(5), "cacheEnabled", "false");
        drain();

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM task_results r JOIN tasks t ON t.id = r.task_id "
                        + "WHERE t.job_id = ? AND r.from_cache", Long.class, second)).isZero();
        assertThat(jobMoney(second, "actual_spend_usd")).isPositive();
    }

    @Test
    void crashedWorkerLeaseIsRecoveredAndTaskCompletes() throws Exception {
        UUID jobId = submit(jsonl(1));
        ClaimedTask crashed = claimOne();          // "worker" claims, then dies without heartbeating
        BigDecimal reservation = crashed.reservedCostUsd();
        expireLease(crashed.taskId());

        assertThat(recovery.recoverExpiredLeases()).isEqualTo(1);

        assertThat(jdbc.queryForObject("SELECT status FROM tasks WHERE id = ?", String.class, crashed.taskId()))
                .isEqualTo("RETRY_WAIT");
        // Unknown outcome: the whole reservation is charged (worst case) and nothing stays reserved.
        assertThat(jobMoney(jobId, "reserved_cost_usd")).isEqualByComparingTo("0");
        assertThat(jobMoney(jobId, "actual_spend_usd")).isEqualByComparingTo(reservation);
        assertRunningCounterConsistent(jobId);

        Thread.sleep(10);
        drain();

        assertThat(jobStatus(jobId)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT attempt_count FROM tasks WHERE id = ?", Integer.class,
                crashed.taskId())).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT outcome FROM task_attempts WHERE task_id = ? ORDER BY lease_version",
                String.class, crashed.taskId())).containsExactly("LEASE_EXPIRED", "SUCCEEDED");
    }

    @Test
    void zombieWorkerCannotCommitAfterLosingLease() throws Exception {
        UUID jobId = submit(jsonl(1), "cacheEnabled", "false");
        ClaimedTask zombie = claimOne();
        expireLease(zombie.taskId());
        recovery.recoverExpiredLeases();
        makeDue();

        ClaimedTask current = claimOne();          // a new owner takes over
        assertThat(current.leaseVersion()).isGreaterThan(zombie.leaseVersion());

        // Heartbeat and completion with the stale fencing token are rejected.
        assertThat(taskRepository.renewLease(zombie.taskId(), zombie.workerId(), zombie.leaseVersion(), 30)).isFalse();
        TaskCompletionService.Result result =
                completions.succeed(zombie, new LlmResponse("stale", 5, 5, "zombie-req"), 10);
        assertThat(result).isEqualTo(TaskCompletionService.Result.LEASE_LOST);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_results", Long.class)).isZero();

        assertThat(completions.succeed(current, new LlmResponse("fresh", 5, 5, "current-req"), 10))
                .isEqualTo(TaskCompletionService.Result.COMMITTED);
        assertThat(jdbc.queryForObject("SELECT result->>'content' FROM task_results", String.class))
                .isEqualTo("fresh");
        assertThat(jobStatus(jobId)).isEqualTo("COMPLETED");
    }

    @Test
    void ambiguousOutcomeIsResolvedFromCacheWithoutPayingTwice() throws Exception {
        // Provider succeeded, but the worker stalled past its lease before persisting the response.
        UUID jobId = submit(jsonl(1));
        ClaimedTask slow = claimOne();
        BigDecimal reservation = slow.reservedCostUsd();
        expireLease(slow.taskId());
        recovery.recoverExpiredLeases();

        TaskCompletionService.Result late =
                completions.succeed(slow, new LlmResponse("late but valid", 10, 10, "req-late"), 31_000);
        assertThat(late).isEqualTo(TaskCompletionService.Result.LEASE_LOST);

        makeDue();
        drain();

        // The retry was served from the cache entry written by the late worker: no second provider call.
        assertThat(jdbc.queryForObject("SELECT from_cache FROM task_results WHERE task_id = ?", Boolean.class,
                slow.taskId())).isTrue();
        assertThat(jdbc.queryForObject("SELECT result->>'content' FROM task_results", String.class))
                .isEqualTo("late but valid");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_attempts WHERE task_id = ?", Long.class,
                slow.taskId())).isEqualTo(1);
        // Spend = the reservation charged once by the reaper (an upper bound of the real cost).
        assertThat(jobMoney(jobId, "actual_spend_usd")).isEqualByComparingTo(reservation);
        assertThat(jobStatus(jobId)).isEqualTo("COMPLETED");
    }

    @Test
    void timeoutsChargeTheReservationConservatively() throws Exception {
        mockProvider.configure(mock(0, 1.0, 0, 0));
        UUID jobId = submit(jsonl(1), "maxAttempts", "2");

        drain();

        assertThat(countTasks(jobId, "DEAD_LETTER")).isEqualTo(1);
        BigDecimal estimate = jdbc.queryForObject("SELECT estimated_cost_usd FROM tasks WHERE job_id = ?",
                BigDecimal.class, jobId);
        assertThat(jobMoney(jobId, "actual_spend_usd")).isEqualByComparingTo(estimate.multiply(BigDecimal.TWO));
        assertThat(jdbc.queryForList("SELECT outcome FROM task_attempts WHERE job_id = ? ORDER BY lease_version",
                String.class, jobId)).containsExactly("AMBIGUOUS", "DEAD_LETTER");
    }

    // ------------------------------------------------------------------ helpers

    private ClaimedTask claimOne() {
        ClaimOutcome outcome = claims.claim(TEST_WORKER);
        assertThat(outcome).isInstanceOf(ClaimOutcome.Claimed.class);
        return ((ClaimOutcome.Claimed) outcome).task();
    }

    private void expireLease(UUID taskId) {
        jdbc.update("UPDATE tasks SET lease_expires_at = now() - interval '1 second' WHERE id = ?", taskId);
    }

    private void makeDue() {
        jdbc.update("UPDATE tasks SET next_attempt_at = now() - interval '1 second' WHERE status = 'RETRY_WAIT'");
    }

    private void assertCountersConsistent(UUID jobId) {
        List<Integer> counters = jdbc.queryForList(
                "SELECT completed_tasks FROM jobs WHERE id = ? UNION ALL SELECT failed_tasks FROM jobs WHERE id = ?",
                Integer.class, jobId, jobId);
        assertThat(counters.get(0)).isEqualTo((int) countTasks(jobId, "SUCCEEDED"));
        assertThat(counters.get(1)).isEqualTo((int) countTasks(jobId, "DEAD_LETTER"));
        assertRunningCounterConsistent(jobId);
    }
}
