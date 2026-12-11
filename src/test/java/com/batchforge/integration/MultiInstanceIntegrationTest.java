package com.batchforge.integration;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.batchforge.BatchForgeApplication;
import com.batchforge.job.JobDtos.JobSubmission;
import com.batchforge.job.JobService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Two complete BatchForge instances (separate Spring contexts, worker pools, schedulers and leases) share one
 * PostgreSQL, the way several containers would in production. PostgreSQL is the only coordination mechanism.
 *
 * <p>Instance B is stopped part-way through (a scale-down or rolling deploy); A must finish the job alone.
 * Hard crashes (SIGKILL) are covered by the lease-expiry tests and by {@code scripts/chaos-multi-instance.sh}.
 */
class MultiInstanceIntegrationTest {

    private static final int TASKS = 300;

    @Test
    void twoInstancesShareOneQueueWithoutDuplicatesAndSurviveOneLeaving() throws Exception {
        // Prepare the database before any instance exists: once A runs, its workers and schedulers query the
        // tables continuously, and cleaning up underneath them is what deadlocked this test in CI.
        TestDatabase.migrate();
        TestDatabase.truncateAll(TestDatabase.dataSource());

        ConfigurableApplicationContext a = start();
        ConfigurableApplicationContext b = null;
        try {
            JdbcTemplate jdbc = a.getBean(JdbcTemplate.class);
            b = start();

            UUID jobId = a.getBean(JobService.class).submit(
                    new JobSubmission("multi-instance", "mock-gpt", null, new BigDecimal("100"), 1000, 10, 64,
                            BigDecimal.ZERO, false),
                    new ByteArrayInputStream(jsonl(TASKS).getBytes(StandardCharsets.UTF_8))).jobId();

            waitUntil(() -> finished(jdbc, jobId) >= TASKS * 0.4, Duration.ofSeconds(60));
            b.close();                                        // B leaves mid-job; its in-flight calls finish first

            waitUntil(() -> "COMPLETED".equals(status(jdbc, jobId))
                    || "COMPLETED_WITH_ERRORS".equals(status(jdbc, jobId)), Duration.ofSeconds(120));

            assertThat(status(jdbc, jobId)).isEqualTo("COMPLETED");
            assertThat(count(jdbc, "SELECT count(*) FROM tasks WHERE job_id = ? AND status = 'SUCCEEDED'", jobId))
                    .isEqualTo(TASKS);
            assertThat(count(jdbc, "SELECT count(*) FROM task_results r JOIN tasks t ON t.id = r.task_id "
                    + "WHERE t.job_id = ?", jobId)).isEqualTo(TASKS);
            // no task was ever successfully committed twice
            assertThat(count(jdbc, "SELECT count(*) FROM (SELECT task_id FROM task_attempts WHERE job_id = ? "
                    + "AND outcome = 'SUCCEEDED' GROUP BY task_id HAVING count(*) > 1) d", jobId)).isZero();
            // nothing left in flight or reserved
            assertThat(count(jdbc, "SELECT count(*) FROM task_attempts WHERE job_id = ? AND outcome = 'IN_PROGRESS'",
                    jobId)).isZero();
            assertThat(jdbc.queryForObject("SELECT running_tasks FROM jobs WHERE id = ?", Integer.class, jobId))
                    .isZero();
            assertThat(jdbc.queryForObject("SELECT reserved_cost_usd FROM jobs WHERE id = ?", BigDecimal.class,
                    jobId)).isEqualByComparingTo("0");
            // both instances did real work
            assertThat(count(jdbc, "SELECT count(DISTINCT regexp_replace(worker_id, '-w[0-9]+$', '')) "
                    + "FROM task_attempts WHERE job_id = ?", jobId)).isEqualTo(2);
        } finally {
            if (b != null && b.isActive()) {
                b.close();
            }
            a.close();
        }
    }

    private static ConfigurableApplicationContext start() {
        // Command-line arguments outrank application.yml (SpringApplicationBuilder.properties would not).
        return new SpringApplicationBuilder(BatchForgeApplication.class)
                .web(WebApplicationType.NONE)
                .run("--spring.datasource.url=" + TestDatabase.url(),
                        "--spring.datasource.username=" + TestDatabase.username(),
                        "--spring.datasource.password=" + TestDatabase.password(),
                        "--spring.datasource.hikari.maximum-pool-size=8",
                        "--spring.main.banner-mode=off",
                        "--batchforge.worker.enabled=true",
                        "--batchforge.worker.pool-size=6",
                        "--batchforge.worker.initial-concurrency=6",
                        "--batchforge.worker.poll-interval-ms=20",
                        "--batchforge.worker.reaper-interval-ms=200",
                        "--batchforge.worker.reconcile-interval-ms=200",
                        "--batchforge.concurrency.mode=FIXED",
                        "--batchforge.concurrency.pause-on-retry-after=false",
                        "--batchforge.retry.base-delay-ms=5",
                        "--batchforge.retry.max-delay-ms=20",
                        "--batchforge.provider.mock.latency-mean-ms=15",
                        "--batchforge.provider.mock.latency-jitter-ms=10",
                        "--batchforge.provider.mock.rate-limit-per-second=0",
                        "--batchforge.provider.mock.transient-error-rate=0.05",
                        "--batchforge.provider.mock.timeout-rate=0.02",
                        "--batchforge.provider.mock.timeout-ms=30");
    }

    private static String jsonl(int count) {
        return IntStream.rangeClosed(1, count)
                .mapToObj(i -> "{\"id\":\"" + i + "\",\"prompt\":\"Multi-instance task " + i + "\"}")
                .collect(Collectors.joining("\n"));
    }

    private static long finished(JdbcTemplate jdbc, UUID jobId) {
        return count(jdbc, "SELECT count(*) FROM tasks WHERE job_id = ? AND status IN ('SUCCEEDED', 'DEAD_LETTER')",
                jobId);
    }

    private static String status(JdbcTemplate jdbc, UUID jobId) {
        return jdbc.queryForObject("SELECT status FROM jobs WHERE id = ?", String.class, jobId);
    }

    private static long count(JdbcTemplate jdbc, String sql, UUID jobId) {
        return jdbc.queryForObject(sql, Long.class, jobId);
    }

    private static void waitUntil(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (!condition.getAsBoolean()) {
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("condition not met within " + timeout);
            }
            Thread.sleep(50);
        }
    }
}
