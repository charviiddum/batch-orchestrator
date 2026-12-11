package com.batchforge.integration;

import java.util.UUID;

import com.batchforge.config.MockProviderProperties;
import com.batchforge.control.ConcurrencyMode;
import com.batchforge.reliability.FailureCategory;
import com.batchforge.task.ClaimOutcome;
import com.batchforge.task.ClaimedTask;
import com.batchforge.task.TaskClaimService;
import com.batchforge.task.TaskCompletionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.lessThan;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AdaptiveConcurrencyAndMetricsIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    TaskClaimService claims;
    @Autowired
    TaskCompletionService completions;

    @Test
    void rateLimitsFromTheProviderReduceConcurrency() throws Exception {
        concurrencyController.configure(ConcurrencyMode.ADAPTIVE, 8);
        // Token bucket of 2 req/s with a 5 ms Retry-After: a sequential drain hits 429s almost immediately.
        mockProvider.configure(new MockProviderProperties(42, 0, 0, 2, 5, 0, 0, 0, 0));
        UUID jobId = submit(jsonl(6));

        drain();

        assertThat(countTasks(jobId, "SUCCEEDED")).isEqualTo(6);
        assertThat(concurrencyController.snapshot().limit()).isLessThan(8);
        assertThat(concurrencyController.snapshot().decreases()).isPositive();
        // Rate-limited attempts were refunded, so nothing was dead-lettered by the 429s.
        assertThat(countTasks(jobId, "DEAD_LETTER")).isZero();

        mvc.perform(get("/api/v1/jobs/{id}/metrics", jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rateLimited", greaterThan(0)))
                .andExpect(jsonPath("$.outcomes.RATE_LIMITED", greaterThan(0)))
                .andExpect(jsonPath("$.outcomes.SUCCEEDED").value(6))
                .andExpect(jsonPath("$.instanceConcurrency.mode").value("ADAPTIVE"))
                .andExpect(jsonPath("$.instanceConcurrency.limit", lessThan(8)))
                .andExpect(jsonPath("$.instanceConcurrency.decreases", greaterThan(0)));
    }

    @Test
    void metricsSummarizeAttemptsLatencyRetriesAndSpend() throws Exception {
        mockProvider.configure(new MockProviderProperties(42, 5, 2, 0, 5, 0.3, 0, 0, 0));
        UUID jobId = submit(jsonl(30), "maxAttempts", "10");
        drain();

        long attempts = jdbc.queryForObject("SELECT count(*) FROM task_attempts WHERE job_id = ?", Long.class, jobId);
        long transientAttempts = jdbc.queryForObject(
                "SELECT count(*) FROM task_attempts WHERE job_id = ? AND outcome = 'TRANSIENT'", Long.class, jobId);
        assertThat(transientAttempts).isPositive();

        mvc.perform(get("/api/v1/jobs/{id}/metrics", jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.succeededTasks").value(30))
                .andExpect(jsonPath("$.attempts").value((int) attempts))
                .andExpect(jsonPath("$.retries").value((int) (attempts - 30)))
                .andExpect(jsonPath("$.outcomes.TRANSIENT").value((int) transientAttempts))
                .andExpect(jsonPath("$.latencyMs.p50", greaterThanOrEqualTo(3.0)))
                .andExpect(jsonPath("$.latencyMs.p95", greaterThanOrEqualTo(3.0)))
                .andExpect(jsonPath("$.throughputTasksPerSecond", greaterThan(0.0)))
                .andExpect(jsonPath("$.elapsedSeconds", greaterThan(0.0)))
                .andExpect(jsonPath("$.spend.reservedUsd").value(0.0))
                .andExpect(jsonPath("$.cacheHits").value(0));
    }

    @Test
    void metricsOfAJobWithoutAttemptsAreEmptyNotErrors() throws Exception {
        UUID jobId = submit(jsonl(2));
        mvc.perform(get("/api/v1/jobs/{id}/metrics", jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.attempts").value(0))
                .andExpect(jsonPath("$.latencyMs.p95").doesNotExist());
        mvc.perform(get("/api/v1/jobs/{id}/metrics", UUID.randomUUID())).andExpect(status().isNotFound());
    }

    @Test
    void retryAfterDelaysDoNotCauseBusyLooping() throws Exception {
        UUID jobId = submit(jsonl(1));
        ClaimedTask task = ((ClaimOutcome.Claimed) claims.claim(TEST_WORKER)).task();
        completions.fail(task, FailureCategory.RATE_LIMITED, "HTTP 429", 429, 400L, 1);

        // For the next ~300 ms the task is not eligible: polling finds nothing and makes no provider calls.
        long deadline = System.currentTimeMillis() + 300;
        int claimsWhileWaiting = 0;
        while (System.currentTimeMillis() < deadline) {
            if (worker.processNext(TEST_WORKER)) {
                claimsWhileWaiting++;
            }
            Thread.sleep(10);
        }
        assertThat(claimsWhileWaiting).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_attempts WHERE job_id = ?", Long.class, jobId))
                .isEqualTo(1);

        Thread.sleep(150);
        assertThat(worker.processNext(TEST_WORKER)).isTrue();
        assertThat(countTasks(jobId, "SUCCEEDED")).isEqualTo(1);
    }

    @Test
    void rateModeIsVisibleInTheAdminApiAndJobMetrics() throws Exception {
        mvc.perform(put("/api/v1/admin/concurrency").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"ADAPTIVE_RATE\",\"rate\":7.5,\"latencyThresholdMs\":3000}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("ADAPTIVE_RATE"))
                .andExpect(jsonPath("$.rate").value(7.5))
                .andExpect(jsonPath("$.slowStart").value(true))
                .andExpect(jsonPath("$.latencyThresholdMs").value(3000));

        UUID jobId = submit(jsonl(1));
        mvc.perform(get("/api/v1/jobs/{id}/metrics", jobId))
                .andExpect(jsonPath("$.instanceConcurrency.rate").value(7.5));

        mvc.perform(put("/api/v1/admin/concurrency").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"ADAPTIVE_RATE\",\"rate\":-1}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/v1/admin/concurrency").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"FIXED\",\"limit\":4}"))
                .andExpect(jsonPath("$.rate").doesNotExist());
    }

    @Test
    void adminApiSwitchesModesAndReconfiguresAtRuntime() throws Exception {
        mvc.perform(put("/api/v1/admin/concurrency").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"FIXED\",\"limit\":3,\"pauseOnRetryAfter\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("FIXED"))
                .andExpect(jsonPath("$.limit").value(3))
                .andExpect(jsonPath("$.pauseOnRetryAfter").value(true));

        UUID jobId = submit(jsonl(1));
        mvc.perform(get("/api/v1/jobs/{id}", jobId)).andExpect(jsonPath("$.currentConcurrency").value(3));

        mvc.perform(put("/api/v1/admin/concurrency").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"limit\":3}"))
                .andExpect(status().isBadRequest());

        mvc.perform(put("/api/v1/admin/retry").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"baseDelayMs\":0,\"maxDelayMs\":0,\"honorRetryAfter\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.honorRetryAfter").value(false));

        mvc.perform(put("/api/v1/admin/mock-provider").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"seed":1,"latencyMeanMs":0,"latencyJitterMs":0,"rateLimitPerSecond":5,
                                 "retryAfterMs":100,"transientErrorRate":0.1,"timeoutRate":0,
                                 "permanentErrorRate":0,"timeoutMs":0}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rateLimitPerSecond").value(5.0));
        assertThat(mockProvider.settings().rateLimitPerSecond()).isEqualTo(5.0);

        mvc.perform(put("/api/v1/admin/mock-provider").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"transientErrorRate\":1.5}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/v1/admin/reset"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.concurrency.mode").value("ADAPTIVE_RATE"))
                .andExpect(jsonPath("$.retry.honorRetryAfter").value(true))
                .andExpect(jsonPath("$.concurrency.pauseOnRetryAfter").value(false));  // application.yml default
    }
}
