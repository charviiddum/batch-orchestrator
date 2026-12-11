package com.batchforge.control;

import java.math.BigDecimal;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Job-level spend control. Invariant (enforced by the database, never by application-side reads):
 *
 * <pre>actual_spend_usd + reserved_cost_usd &lt;= max_budget_usd   (at reservation time)</pre>
 *
 * Every method must run inside the caller's transaction, together with the task-row update that
 * records/clears the per-task reservation, so a reservation is created and released exactly once.
 */
@Service
public class BudgetService {

    private final JdbcTemplate jdbc;

    public BudgetService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Atomically reserves {@code amount}. The check and the increment are one conditional UPDATE, so
     * concurrent workers cannot oversubscribe the budget based on stale values.
     * Also moves a QUEUED job to RUNNING on its first reservation.
     *
     * @return false if the job is not runnable or the reservation would exceed the budget
     */
    public boolean reserve(UUID jobId, BigDecimal amount) {
        int updated = jdbc.update("""
                        UPDATE jobs
                        SET reserved_cost_usd = reserved_cost_usd + ?,
                            status = CASE WHEN status = 'QUEUED' THEN 'RUNNING' ELSE status END,
                            updated_at = now()
                        WHERE id = ?
                          AND status IN ('QUEUED', 'RUNNING')
                          AND actual_spend_usd + reserved_cost_usd + ? <= max_budget_usd
                        """,
                amount, jobId, amount);
        return updated == 1;
    }

    /**
     * Releases a reservation and records what was actually spent. {@code actual} may exceed {@code reserved}
     * (e.g. a real provider used more tokens than estimated); the overshoot is recorded truthfully and the
     * reconciler will pause the job if nothing else fits.
     */
    public void settle(UUID jobId, BigDecimal reserved, BigDecimal actual) {
        int updated = jdbc.update("""
                        UPDATE jobs
                        SET reserved_cost_usd = reserved_cost_usd - ?,
                            actual_spend_usd = actual_spend_usd + ?,
                            updated_at = now()
                        WHERE id = ?
                        """,
                reserved, actual, jobId);
        if (updated != 1) {
            throw new IllegalStateException("Job " + jobId + " not found while settling budget");
        }
    }
}
