package com.batchforge.job;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.batchforge.task.TaskStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JobRepository {

    private final JdbcTemplate jdbc;

    public JobRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(Job job) {
        jdbc.update("""
                        INSERT INTO jobs (id, name, model, prompt_template, status, total_tasks, max_budget_usd,
                                          max_concurrency, max_attempts, max_output_tokens, temperature, cache_enabled)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                job.id(), job.name(), job.model(), job.promptTemplate(), job.status().name(), job.totalTasks(),
                job.maxBudgetUsd(), job.maxConcurrency(), job.maxAttempts(), job.maxOutputTokens(),
                job.temperature(), job.cacheEnabled());
    }

    public Optional<Job> findById(UUID id) {
        return jdbc.query("SELECT * FROM jobs WHERE id = ?", JobRepository::mapJob, id).stream().findFirst();
    }

    /** Authoritative per-status task counts, computed from the tasks table (not the cached counters). */
    public Map<TaskStatus, Long> taskCounts(UUID jobId) {
        Map<TaskStatus, Long> counts = new EnumMap<>(TaskStatus.class);
        for (TaskStatus s : TaskStatus.values()) {
            counts.put(s, 0L);
        }
        jdbc.query("SELECT status, count(*) AS n FROM tasks WHERE job_id = ? GROUP BY status",
                rs -> {
                    counts.put(TaskStatus.valueOf(rs.getString("status")), rs.getLong("n"));
                }, jobId);
        return counts;
    }

    /** @return number of rows updated (0 when the job is missing or not in an allowed state) */
    public int transition(UUID jobId, List<JobStatus> from, JobStatus to) {
        String placeholders = String.join(",", from.stream().map(s -> "?").toList());
        Object[] args = new Object[from.size() + 2];
        args[0] = to.name();
        args[1] = jobId;
        for (int i = 0; i < from.size(); i++) {
            args[i + 2] = from.get(i).name();
        }
        return jdbc.update("UPDATE jobs SET status = ?, updated_at = now() WHERE id = ? AND status IN ("
                + placeholders + ")", args);
    }

    /** Sets a new budget; a budget-paused job becomes runnable again (the reconciler re-pauses it if still short). */
    public int updateBudget(UUID jobId, BigDecimal maxBudgetUsd) {
        return jdbc.update("""
                        UPDATE jobs
                        SET max_budget_usd = ?,
                            status = CASE WHEN status = 'PAUSED_BUDGET' THEN 'RUNNING' ELSE status END,
                            updated_at = now()
                        WHERE id = ?
                        """,
                maxBudgetUsd, jobId);
    }

    public void incrementCompleted(UUID jobId) {
        jdbc.update("""
                UPDATE jobs
                SET completed_tasks = completed_tasks + 1,
                    status = CASE WHEN status = 'QUEUED' THEN 'RUNNING' ELSE status END,
                    updated_at = now()
                WHERE id = ?
                """, jobId);
    }

    public void incrementFailed(UUID jobId) {
        jdbc.update("UPDATE jobs SET failed_tasks = failed_tasks + 1, updated_at = now() WHERE id = ?", jobId);
    }

    /**
     * Marks the job finished once no task is PENDING, RETRY_WAIT or RUNNING.
     *
     * <p>Callers update the job row (counters/budget) earlier in the same transaction, which takes the job
     * row lock. Concurrent finishers are therefore serialized, and the last one's statement (READ COMMITTED,
     * fresh snapshot per statement) sees every other task's committed terminal state.
     */
    public int finalizeIfDone(UUID jobId) {
        return jdbc.update(FINALIZE_SQL + " AND j.id = ?", jobId);
    }

    /** Safety net run by the reconciler for every active job. */
    public int finalizeAllDone() {
        return jdbc.update(FINALIZE_SQL);
    }

    private static final String FINALIZE_SQL = """
            UPDATE jobs j
            SET status = CASE WHEN EXISTS (SELECT 1 FROM tasks d WHERE d.job_id = j.id AND d.status = 'DEAD_LETTER')
                              THEN 'COMPLETED_WITH_ERRORS' ELSE 'COMPLETED' END,
                updated_at = now()
            WHERE j.status IN ('QUEUED', 'RUNNING', 'PAUSED', 'PAUSED_BUDGET')
              AND NOT EXISTS (SELECT 1 FROM tasks t
                              WHERE t.job_id = j.id AND t.status IN ('PENDING', 'RETRY_WAIT', 'RUNNING'))
            """;

    /**
     * Pauses runnable jobs that cannot afford any of their remaining tasks and have nothing in flight
     * (with in-flight reservations, settling them may free budget, so we wait).
     *
     * @return ids of jobs that were paused
     */
    public List<UUID> pauseBudgetExhausted() {
        return jdbc.query("""
                        UPDATE jobs j
                        SET status = 'PAUSED_BUDGET', updated_at = now()
                        WHERE j.status IN ('QUEUED', 'RUNNING')
                          AND j.reserved_cost_usd = 0
                          AND EXISTS (SELECT 1 FROM tasks t
                                      WHERE t.job_id = j.id AND t.status IN ('PENDING', 'RETRY_WAIT'))
                          AND NOT EXISTS (SELECT 1 FROM tasks t
                                          WHERE t.job_id = j.id AND t.status IN ('PENDING', 'RETRY_WAIT')
                                            AND j.actual_spend_usd + t.estimated_cost_usd <= j.max_budget_usd)
                        RETURNING j.id
                        """,
                (rs, n) -> rs.getObject("id", UUID.class));
    }

    static Job mapJob(ResultSet rs, int rowNum) throws SQLException {
        return new Job(
                rs.getObject("id", UUID.class),
                rs.getString("name"),
                rs.getString("model"),
                rs.getString("prompt_template"),
                JobStatus.valueOf(rs.getString("status")),
                rs.getInt("total_tasks"),
                rs.getInt("completed_tasks"),
                rs.getInt("failed_tasks"),
                rs.getBigDecimal("max_budget_usd"),
                rs.getBigDecimal("reserved_cost_usd"),
                rs.getBigDecimal("actual_spend_usd"),
                rs.getInt("max_concurrency"),
                rs.getInt("max_attempts"),
                rs.getInt("max_output_tokens"),
                rs.getBigDecimal("temperature"),
                rs.getBoolean("cache_enabled"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }
}
