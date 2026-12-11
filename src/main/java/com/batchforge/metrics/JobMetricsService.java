package com.batchforge.metrics;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import com.batchforge.common.NotFoundException;
import com.batchforge.control.AdaptiveConcurrencyController;
import com.batchforge.job.Job;
import com.batchforge.job.JobRepository;
import com.batchforge.task.TaskStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class JobMetricsService {

    private final JdbcTemplate jdbc;
    private final JobRepository jobs;
    private final AdaptiveConcurrencyController concurrency;

    public JobMetricsService(JdbcTemplate jdbc, JobRepository jobs, AdaptiveConcurrencyController concurrency) {
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.concurrency = concurrency;
    }

    private record AttemptStats(long attempts, long tasksAttempted, long rateLimited, JobMetrics.Latency latency) {
    }

    private record Timing(double elapsedSeconds, long cacheHits, BigDecimal estimatedMax) {
    }

    public JobMetrics metrics(UUID jobId) {
        Job job = jobs.findById(jobId).orElseThrow(() -> new NotFoundException("Job " + jobId + " not found"));
        Map<TaskStatus, Long> counts = jobs.taskCounts(jobId);

        AttemptStats stats = jdbc.queryForObject("""
                        SELECT count(*) AS attempts,
                               count(DISTINCT task_id) AS tasks_attempted,
                               count(*) FILTER (WHERE http_status = 429) AS rate_limited,
                               avg(latency_ms) FILTER (WHERE outcome = 'SUCCEEDED') AS avg_latency,
                               percentile_cont(0.50) WITHIN GROUP (ORDER BY latency_ms)
                                   FILTER (WHERE outcome = 'SUCCEEDED') AS p50,
                               percentile_cont(0.95) WITHIN GROUP (ORDER BY latency_ms)
                                   FILTER (WHERE outcome = 'SUCCEEDED') AS p95,
                               percentile_cont(0.99) WITHIN GROUP (ORDER BY latency_ms)
                                   FILTER (WHERE outcome = 'SUCCEEDED') AS p99,
                               max(latency_ms) FILTER (WHERE outcome = 'SUCCEEDED') AS max_latency
                        FROM task_attempts
                        WHERE job_id = ?
                        """,
                (rs, n) -> new AttemptStats(
                        rs.getLong("attempts"),
                        rs.getLong("tasks_attempted"),
                        rs.getLong("rate_limited"),
                        new JobMetrics.Latency(nullableDouble(rs, "avg_latency"), nullableDouble(rs, "p50"),
                                nullableDouble(rs, "p95"), nullableDouble(rs, "p99"),
                                nullableDouble(rs, "max_latency"))),
                jobId);

        Timing timing = jdbc.queryForObject("""
                        SELECT EXTRACT(EPOCH FROM (
                                 COALESCE(
                                   CASE WHEN j.status IN ('COMPLETED', 'COMPLETED_WITH_ERRORS', 'FAILED')
                                        THEN GREATEST(
                                               (SELECT max(r.completed_at) FROM task_results r
                                                JOIN tasks t ON t.id = r.task_id WHERE t.job_id = j.id),
                                               (SELECT max(a.finished_at) FROM task_attempts a WHERE a.job_id = j.id))
                                   END,
                                   now()) - j.created_at))::double precision AS elapsed_seconds,
                               (SELECT count(*) FROM task_results r JOIN tasks t ON t.id = r.task_id
                                WHERE t.job_id = j.id AND r.from_cache) AS cache_hits,
                               (SELECT COALESCE(sum(estimated_cost_usd), 0) FROM tasks t
                                WHERE t.job_id = j.id) AS estimated_max
                        FROM jobs j
                        WHERE j.id = ?
                        """,
                (rs, n) -> new Timing(rs.getDouble("elapsed_seconds"), rs.getLong("cache_hits"),
                        rs.getBigDecimal("estimated_max")),
                jobId);

        Map<String, Long> outcomes = new LinkedHashMap<>();
        jdbc.query("SELECT outcome, count(*) AS n FROM task_attempts WHERE job_id = ? GROUP BY outcome ORDER BY outcome",
                rs -> {
                    outcomes.put(rs.getString("outcome"), rs.getLong("n"));
                }, jobId);

        long succeeded = counts.get(TaskStatus.SUCCEEDED);
        double elapsed = Math.max(0.0, timing.elapsedSeconds());
        double throughput = elapsed > 0 ? round(succeeded / elapsed) : 0.0;
        AdaptiveConcurrencyController.Snapshot c = concurrency.snapshot();

        return new JobMetrics(
                job.id(), job.status(), job.totalTasks(), succeeded, counts.get(TaskStatus.DEAD_LETTER),
                timing.cacheHits(), round(elapsed), throughput,
                stats.attempts(), stats.attempts() - stats.tasksAttempted(), stats.rateLimited(), outcomes,
                stats.latency(),
                new JobMetrics.Spend(job.actualSpendUsd(), job.reservedCostUsd(), job.maxBudgetUsd(),
                        timing.estimatedMax()),
                new JobMetrics.InstanceConcurrency(c.mode(), c.limit(), c.inFlight(), c.min(), c.max(),
                        c.increases(), c.decreases(), c.rateLimitSignals(), c.rate()));
    }

    private static Double nullableDouble(ResultSet rs, String column) throws SQLException {
        double value = rs.getDouble(column);
        return rs.wasNull() ? null : round(value);
    }

    private static double round(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }
}
