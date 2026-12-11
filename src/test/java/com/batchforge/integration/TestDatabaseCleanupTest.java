package com.batchforge.integration;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Regression tests for the CI failure "TRUNCATE ... deadlock detected" in {@link MultiInstanceIntegrationTest}.
 *
 * <p>Both tests build the interleaving that deadlocked: a background transaction (like the reconciler's
 * {@code UPDATE jobs ... WHERE NOT EXISTS (SELECT ... FROM tasks)}) holds a lock on {@code jobs} and then needs
 * {@code tasks}, while the cleanup needs every table. No sleeps decide the outcome: each step waits for the
 * previous one to be visible in PostgreSQL.
 */
class TestDatabaseCleanupTest {

    private static DataSource dataSource;

    @BeforeAll
    static void database() {
        TestDatabase.migrate();
        dataSource = TestDatabase.dataSource();
    }

    /** Reproduces the failure, so the second test is known to exercise the real problem. */
    @Test
    void plainTruncateDeadlocksWithABackgroundTransactionThatLocksJobsThenTasks() throws Exception {
        try (Connection background = dataSource.getConnection()) {
            background.setAutoCommit(false);
            try (Statement s = background.createStatement()) {
                s.execute("SELECT count(*) FROM jobs");                       // holds ACCESS SHARE on jobs

                CompletableFuture<Void> truncate = CompletableFuture.runAsync(() ->
                        new JdbcTemplate(dataSource).execute(
                                "TRUNCATE task_attempts, task_results, result_cache, tasks, jobs CASCADE"));
                // The TRUNCATE has locked tasks and is now waiting for jobs.
                waitUntil(this::truncateIsWaitingForALock, Duration.ofSeconds(10));

                Throwable backgroundError = catchThrowable(() -> s.execute("SELECT count(*) FROM tasks"));
                background.rollback();
                Throwable truncateError = catchThrowable(() -> truncate.get(10, TimeUnit.SECONDS));

                // PostgreSQL aborts one of the two (in CI it was the TRUNCATE).
                assertThat(isDeadlock(backgroundError) || isDeadlock(truncateError)).isTrue();
            }
        }
    }

    @Test
    void truncateAllNeverWaitsWhileHoldingALockSoTheBackgroundTransactionProceeds() throws Exception {
        new JdbcTemplate(dataSource).update(
                "INSERT INTO result_cache (idempotency_key, result) VALUES ('cleanup-test', '{}'::jsonb)");
        AtomicInteger attempts = new AtomicInteger();
        try (Connection background = dataSource.getConnection()) {
            background.setAutoCommit(false);
            try (Statement s = background.createStatement()) {
                s.execute("SET LOCAL statement_timeout = '5s'");
                s.execute("SELECT count(*) FROM jobs");                       // holds ACCESS SHARE on jobs

                CompletableFuture<Void> cleanup = CompletableFuture.runAsync(() ->
                        TestDatabase.truncateAll(dataSource, attempts));
                waitUntil(() -> attempts.get() >= 2, Duration.ofSeconds(10));  // it has found jobs busy and retried

                s.execute("SELECT count(*) FROM tasks");                      // the step that deadlocked: must succeed
                background.commit();

                cleanup.get(10, TimeUnit.SECONDS);                            // then the cleanup gets every lock
            }
        }
        assertThat(new JdbcTemplate(dataSource).queryForObject("SELECT count(*) FROM result_cache", Long.class))
                .isZero();
    }

    private boolean truncateIsWaitingForALock() {
        Long waiting = new JdbcTemplate(dataSource).queryForObject("""
                SELECT count(*) FROM pg_stat_activity
                WHERE wait_event_type = 'Lock' AND query LIKE 'TRUNCATE%'
                """, Long.class);
        return waiting != null && waiting > 0;
    }

    private static boolean isDeadlock(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && "40P01".equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    private static void waitUntil(BooleanSupplier condition, Duration timeout) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (!condition.getAsBoolean()) {
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("condition not met within " + timeout);
            }
            Thread.sleep(5);
        }
    }
}
