package com.batchforge.control;

import java.math.BigDecimal;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Job-level admission control: spend AND concurrency. Both invariants are enforced by the database in one
 * conditional UPDATE, never by application-side reads:
 *
 * <pre>
 *   actual_spend_usd + reserved_cost_usd + estimate &lt;= max_budget_usd
 *   running_tasks &lt; max_concurrency
 * </pre>
 *
 * Every method must run inside the caller's transaction, together with the task-row update that records or
 * clears the per-task reservation, so a slot and its reservation are taken and released exactly once.
 */
@Service
public class BudgetService {

    private final JdbcTemplate jdbc;

    public BudgetService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Atomically reserves {@code amount} and one concurrency slot. Concurrent workers cannot oversubscribe either,
     * because the check and the increment are a single statement serialized by the job row lock.
     * Also moves a QUEUED job to RUNNING on its first reservation.
     *
     * @return false if the job is not runnable, is at its concurrency limit, or cannot afford the request
     */
    public boolean reserve(UUID jobId, BigDecimal amount) {
        int updated = jdbc.update("""
                        UPDATE jobs
                        SET reserved_cost_usd = reserved_cost_usd + ?,
                            running_tasks = running_tasks + 1,
                            status = CASE WHEN status = 'QUEUED' THEN 'RUNNING' ELSE status END,
                            updated_at = now()
                        WHERE id = ?
                          AND status IN ('QUEUED', 'RUNNING')
                          AND running_tasks < max_concurrency
                          AND actual_spend_usd + reserved_cost_usd + ? <= max_budget_usd
                        """,
                amount, jobId, amount);
        return updated == 1;
    }

    /**
     * Releases a reservation and its concurrency slot, and records what was actually spent. {@code actual} may
     * exceed {@code reserved} (e.g. a real provider used more tokens than estimated); the overshoot is recorded
     * truthfully and the reconciler pauses the job if nothing else fits.
     */
    public void settle(UUID jobId, BigDecimal reserved, BigDecimal actual) {
        int updated = jdbc.update("""
                        UPDATE jobs
                        SET reserved_cost_usd = reserved_cost_usd - ?,
                            actual_spend_usd = actual_spend_usd + ?,
                            running_tasks = running_tasks - 1,
                            updated_at = now()
                        WHERE id = ?
                        """,
                reserved, actual, jobId);
        if (updated != 1) {
            throw new IllegalStateException("Job " + jobId + " not found while settling budget");
        }
    }
}
