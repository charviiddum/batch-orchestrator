package com.batchforge.integration;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the real background worker pool, heartbeat, reaper and reconciler against a mock provider with
 * latency and injected failures. The context is discarded afterwards so its background threads never touch
 * the database used by other test classes.
 */
@TestPropertySource(properties = {
        "batchforge.worker.enabled=true",
        "batchforge.worker.pool-size=8",
        "batchforge.worker.initial-concurrency=8",
        "batchforge.worker.poll-interval-ms=20",
        "batchforge.worker.reaper-interval-ms=200",
        "batchforge.worker.reconcile-interval-ms=200",
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WorkerPoolEndToEndTest extends AbstractIntegrationTest {

    @Test
    void backgroundWorkersProcessAJobWithFailuresToCompletion() throws Exception {
        mockProvider.configure(new com.batchforge.config.MockProviderProperties(
                7, 10, 5, 0, 5, 0.10, 0.02, 0.0, 20));
        String data = jsonl(150) + "\n{\"id\":\"poison\",\"prompt\":\"bad __POISON__ input\"}";
        UUID jobId = submit(data, "maxConcurrency", "8", "maxAttempts", "6");

        Instant deadline = Instant.now().plus(Duration.ofSeconds(60));
        String status = jobStatus(jobId);
        while (!status.startsWith("COMPLETED") && Instant.now().isBefore(deadline)) {
            Thread.sleep(100);
            status = jobStatus(jobId);
        }

        assertThat(status).isEqualTo("COMPLETED_WITH_ERRORS");
        assertThat(countTasks(jobId, "SUCCEEDED")).isEqualTo(150);
        assertThat(countTasks(jobId, "DEAD_LETTER")).isEqualTo(1);
        assertThat(jobMoney(jobId, "reserved_cost_usd")).isEqualByComparingTo("0");
        // More than one worker thread actually executed tasks.
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT worker_id) FROM task_attempts WHERE job_id = ?",
                Long.class, jobId)).isGreaterThan(1);
    }
}
