package com.batchforge.task;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * All task state transitions are conditional UPDATEs. Writes made on behalf of a worker are fenced by
 * {@code status = 'RUNNING' AND lease_owner = ? AND lease_version = ?}.
 */
@Repository
public class TaskRepository {

    public record NewTask(UUID id, int lineNo, String inputJson, String prompt, String idempotencyKey,
                          BigDecimal estimatedCostUsd) {
    }

    /** An input line identical to an earlier one: served by that line's task instead of a second provider call. */
    public record NewAlias(int lineNo, String inputJson, UUID taskId) {
    }

    /** A task row locked by {@link #lockNextEligible()}, joined with the job settings needed to run it. */
    public record Candidate(UUID taskId, UUID jobId, String prompt, String idempotencyKey,
                            BigDecimal estimatedCostUsd, int maxAttempts, String model, int maxOutputTokens,
                            BigDecimal temperature, boolean cacheEnabled) {
    }

    public record Lease(long leaseVersion, int attemptNo) {
    }

    public record ExpiredTask(UUID taskId, UUID jobId, int attemptCount, int maxAttempts,
                              BigDecimal reservedCostUsd, long leaseVersion, String leaseOwner) {
    }

    private final JdbcTemplate jdbc;

    public TaskRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void batchInsert(UUID jobId, int maxAttempts, List<NewTask> tasks) {
        jdbc.batchUpdate("""
                        INSERT INTO tasks (id, job_id, line_no, input_data, prompt, idempotency_key, status,
                                           max_attempts, estimated_cost_usd)
                        VALUES (?, ?, ?, ?::jsonb, ?, ?, 'PENDING', ?, ?)
                        ON CONFLICT (job_id, idempotency_key) DO NOTHING
                        """,
                tasks, 1000, (ps, t) -> {
                    ps.setObject(1, t.id());
                    ps.setObject(2, jobId);
                    ps.setInt(3, t.lineNo());
                    ps.setString(4, t.inputJson());
                    ps.setString(5, t.prompt());
                    ps.setString(6, t.idempotencyKey());
                    ps.setInt(7, maxAttempts);
                    ps.setBigDecimal(8, t.estimatedCostUsd());
                });
    }

    public void batchInsertAliases(UUID jobId, List<NewAlias> aliases) {
        jdbc.batchUpdate("""
                        INSERT INTO task_aliases (job_id, line_no, input_data, task_id)
                        VALUES (?, ?, ?::jsonb, ?)
                        """,
                aliases, 1000, (ps, a) -> {
                    ps.setObject(1, jobId);
                    ps.setInt(2, a.lineNo());
                    ps.setString(3, a.inputJson());
                    ps.setObject(4, a.taskId());
                });
    }

    // ------------------------------------------------------------------ claiming

    /**
     * Locks the oldest eligible task. Eligibility:
     * <ul>
     *   <li>PENDING, or RETRY_WAIT whose backoff has elapsed (so no separate "promoter" job is needed)</li>
     *   <li>its job is QUEUED or RUNNING (paused jobs are skipped)</li>
     *   <li>its job can still afford the task's worst-case cost</li>
     *   <li>its job is below its own max_concurrency (a pre-filter only; the authoritative check is the
     *       conditional reservation UPDATE in {@code BudgetService.reserve})</li>
     * </ul>
     * {@code FOR UPDATE OF t SKIP LOCKED} makes concurrent claimers pick different rows without blocking.
     */
    public Optional<Candidate> lockNextEligible() {
        return jdbc.query("""
                        SELECT t.id, t.job_id, t.prompt, t.idempotency_key, t.estimated_cost_usd, t.max_attempts,
                               j.model, j.max_output_tokens, j.temperature, j.cache_enabled
                        FROM tasks t
                        JOIN jobs j ON j.id = t.job_id
                        WHERE t.status IN ('PENDING', 'RETRY_WAIT')
                          AND (t.next_attempt_at IS NULL OR t.next_attempt_at <= now())
                          AND j.status IN ('QUEUED', 'RUNNING')
                          AND j.actual_spend_usd + j.reserved_cost_usd + t.estimated_cost_usd <= j.max_budget_usd
                          AND j.running_tasks < j.max_concurrency
                        ORDER BY t.created_at, t.line_no
                        LIMIT 1
                        FOR UPDATE OF t SKIP LOCKED
                        """,
                (rs, n) -> new Candidate(
                        rs.getObject("id", UUID.class),
                        rs.getObject("job_id", UUID.class),
                        rs.getString("prompt"),
                        rs.getString("idempotency_key"),
                        rs.getBigDecimal("estimated_cost_usd"),
                        rs.getInt("max_attempts"),
                        rs.getString("model"),
                        rs.getInt("max_output_tokens"),
                        rs.getBigDecimal("temperature"),
                        rs.getBoolean("cache_enabled")))
                .stream().findFirst();
    }

    /** Must be called on a row locked by {@link #lockNextEligible()} in the same transaction. */
    public Lease markClaimed(UUID taskId, String workerId, int leaseSeconds, BigDecimal reservedCostUsd) {
        return jdbc.queryForObject("""
                        UPDATE tasks
                        SET status = 'RUNNING',
                            lease_owner = ?,
                            lease_version = lease_version + 1,
                            lease_expires_at = now() + (CAST(? AS double precision) * interval '1 second'),
                            heartbeat_at = now(),
                            attempt_count = attempt_count + 1,
                            reserved_cost_usd = ?,
                            next_attempt_at = NULL,
                            updated_at = now()
                        WHERE id = ?
                        RETURNING lease_version, attempt_count
                        """,
                (rs, n) -> new Lease(rs.getLong("lease_version"), rs.getInt("attempt_count")),
                workerId, leaseSeconds, reservedCostUsd, taskId);
    }

    public void markSucceededFromCache(UUID taskId) {
        jdbc.update("""
                UPDATE tasks
                SET status = 'SUCCEEDED', next_attempt_at = NULL, last_error = NULL, updated_at = now()
                WHERE id = ? AND status IN ('PENDING', 'RETRY_WAIT')
                """, taskId);
    }

    // ------------------------------------------------------------------ fenced worker writes

    /**
     * Locks the task if (and only if) this worker still owns it.
     *
     * @return the reservation held by this attempt, or empty if ownership was lost
     */
    public Optional<BigDecimal> lockOwned(UUID taskId, String workerId, long leaseVersion) {
        return jdbc.query("""
                        SELECT reserved_cost_usd FROM tasks
                        WHERE id = ? AND status = 'RUNNING' AND lease_owner = ? AND lease_version = ?
                        FOR UPDATE
                        """,
                (rs, n) -> rs.getBigDecimal("reserved_cost_usd"),
                taskId, workerId, leaseVersion).stream().findFirst();
    }

    public boolean renewLease(UUID taskId, String workerId, long leaseVersion, int leaseSeconds) {
        return jdbc.update("""
                        UPDATE tasks
                        SET heartbeat_at = now(),
                            lease_expires_at = now() + (CAST(? AS double precision) * interval '1 second')
                        WHERE id = ? AND status = 'RUNNING' AND lease_owner = ? AND lease_version = ?
                        """,
                leaseSeconds, taskId, workerId, leaseVersion) == 1;
    }

    // The following transitions are only called after lockOwned()/lockExpired() returned the row,
    // inside the same transaction, so the row lock guarantees a single winner.

    public void markSucceeded(UUID taskId, String providerRequestId) {
        jdbc.update("""
                UPDATE tasks
                SET status = 'SUCCEEDED', lease_owner = NULL, lease_expires_at = NULL, heartbeat_at = NULL,
                    reserved_cost_usd = 0, next_attempt_at = NULL, provider_request_id = ?, last_error = NULL,
                    updated_at = now()
                WHERE id = ? AND status = 'RUNNING'
                """, providerRequestId, taskId);
    }

    /**
     * @param refundAttempt true for rate limiting: a 429 is back-pressure, not a failure of this request,
     *                      so it does not consume one of the task's retry attempts
     */
    public void markRetryWait(UUID taskId, long delayMs, boolean refundAttempt, String error) {
        jdbc.update("""
                        UPDATE tasks
                        SET status = 'RETRY_WAIT', lease_owner = NULL, lease_expires_at = NULL, heartbeat_at = NULL,
                            reserved_cost_usd = 0,
                            next_attempt_at = now() + (CAST(? AS double precision) * interval '1 millisecond'),
                            attempt_count = attempt_count - ?,
                            last_error = ?, updated_at = now()
                        WHERE id = ? AND status = 'RUNNING'
                        """,
                delayMs, refundAttempt ? 1 : 0, truncate(error), taskId);
    }

    public void markDeadLetter(UUID taskId, String error) {
        jdbc.update("""
                UPDATE tasks
                SET status = 'DEAD_LETTER', lease_owner = NULL, lease_expires_at = NULL, heartbeat_at = NULL,
                    reserved_cost_usd = 0, next_attempt_at = NULL, last_error = ?, updated_at = now()
                WHERE id = ? AND status = 'RUNNING'
                """, truncate(error), taskId);
    }

    // ------------------------------------------------------------------ lease recovery

    public List<UUID> findExpiredLeaseIds(int limit) {
        return jdbc.query("""
                        SELECT id FROM tasks
                        WHERE status = 'RUNNING' AND lease_expires_at < now()
                        ORDER BY lease_expires_at
                        LIMIT ?
                        """,
                (rs, n) -> rs.getObject("id", UUID.class), limit);
    }

    /** Re-checks expiry under a row lock; SKIP LOCKED so a finishing worker or another reaper wins quietly. */
    public Optional<ExpiredTask> lockExpired(UUID taskId) {
        return jdbc.query("""
                        SELECT id, job_id, attempt_count, max_attempts, reserved_cost_usd, lease_version, lease_owner
                        FROM tasks
                        WHERE id = ? AND status = 'RUNNING' AND lease_expires_at < now()
                        FOR UPDATE SKIP LOCKED
                        """,
                (rs, n) -> new ExpiredTask(
                        rs.getObject("id", UUID.class),
                        rs.getObject("job_id", UUID.class),
                        rs.getInt("attempt_count"),
                        rs.getInt("max_attempts"),
                        rs.getBigDecimal("reserved_cost_usd"),
                        rs.getLong("lease_version"),
                        rs.getString("lease_owner")),
                taskId).stream().findFirst();
    }

    // ------------------------------------------------------------------ attempt log

    public void insertAttempt(UUID taskId, UUID jobId, int attemptNo, long leaseVersion, String workerId) {
        jdbc.update("""
                        INSERT INTO task_attempts (task_id, job_id, attempt_no, lease_version, worker_id)
                        VALUES (?, ?, ?, ?, ?)
                        """,
                taskId, jobId, attemptNo, leaseVersion, workerId);
    }

    public void finishAttempt(UUID taskId, long leaseVersion, String outcome, Integer httpStatus,
                              Long latencyMs, String error) {
        jdbc.update("""
                        UPDATE task_attempts
                        SET outcome = ?, http_status = ?, latency_ms = ?, error = ?, finished_at = now()
                        WHERE task_id = ? AND lease_version = ?
                        """,
                outcome, httpStatus, latencyMs, truncate(error), taskId, leaseVersion);
    }

    // ------------------------------------------------------------------ read models

    public List<TaskView> findPage(UUID jobId, TaskStatus status, int limit, long offset) {
        List<Object> args = new ArrayList<>();
        args.add(jobId);
        String filter = "";
        if (status != null) {
            filter = " AND status = ?";
            args.add(status.name());
        }
        args.add(limit);
        args.add(offset);
        return jdbc.query("""
                        SELECT id, line_no, input_data->>'id' AS external_id, status, attempt_count, max_attempts,
                               lease_owner, next_attempt_at, last_error, updated_at
                        FROM tasks
                        WHERE job_id = ?""" + filter + """
                         ORDER BY line_no
                        LIMIT ? OFFSET ?
                        """,
                (rs, n) -> new TaskView(
                        rs.getObject("id", UUID.class),
                        rs.getInt("line_no"),
                        rs.getString("external_id"),
                        TaskStatus.valueOf(rs.getString("status")),
                        rs.getInt("attempt_count"),
                        rs.getInt("max_attempts"),
                        rs.getString("lease_owner"),
                        rs.getObject("next_attempt_at", OffsetDateTime.class),
                        rs.getString("last_error"),
                        rs.getObject("updated_at", OffsetDateTime.class)),
                args.toArray());
    }

    public long count(UUID jobId, TaskStatus status) {
        if (status == null) {
            return jdbc.queryForObject("SELECT count(*) FROM tasks WHERE job_id = ?", Long.class, jobId);
        }
        return jdbc.queryForObject("SELECT count(*) FROM tasks WHERE job_id = ? AND status = ?", Long.class,
                jobId, status.name());
    }

    static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= 2000 ? s : s.substring(0, 2000);
    }
}
