package com.batchforge.integration;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * The PostgreSQL used by integration tests: one Testcontainers instance per test JVM (Docker required), or an
 * existing database when {@code BATCHFORGE_TEST_DB_URL} is set (plus {@code BATCHFORGE_TEST_DB_USER} and
 * {@code BATCHFORGE_TEST_DB_PASSWORD}). Tests TRUNCATE every table, so never point this at real data.
 */
final class TestDatabase {

    private static final String EXTERNAL_URL = System.getenv("BATCHFORGE_TEST_DB_URL");
    private static PostgreSQLContainer<?> container;

    private TestDatabase() {
    }

    static synchronized String url() {
        if (useExternal()) {
            return EXTERNAL_URL;
        }
        return container().getJdbcUrl();
    }

    static synchronized String username() {
        return useExternal() ? envOr("BATCHFORGE_TEST_DB_USER", "batchforge") : container().getUsername();
    }

    static synchronized String password() {
        return useExternal() ? envOr("BATCHFORGE_TEST_DB_PASSWORD", "batchforge") : container().getPassword();
    }

    /** Every application table; CASCADE would reach the same set, but locking needs them named. */
    static final String ALL_TABLES = "jobs, tasks, task_aliases, task_attempts, task_results, result_cache";

    /** SQLSTATE for "could not obtain lock" (LOCK ... NOWAIT). */
    private static final String LOCK_NOT_AVAILABLE = "55P03";

    /** A connection pool-free DataSource, for tests that need the database before any Spring context exists. */
    static DataSource dataSource() {
        return new DriverManagerDataSource(url(), username(), password());
    }

    /** Applies the application's Flyway migrations (idempotent), as Spring Boot would on startup. */
    static void migrate() {
        Flyway.configure().dataSource(url(), username(), password()).load().migrate();
    }

    /** Empties every application table. See {@link #truncateAll(DataSource, AtomicInteger)}. */
    static void truncateAll(DataSource dataSource) {
        truncateAll(dataSource, new AtomicInteger());
    }

    /**
     * Empties every application table without risking a deadlock against background work.
     *
     * <p>A plain {@code TRUNCATE a, b, c} takes ACCESS EXCLUSIVE locks one table at a time and waits for each while
     * holding the earlier ones. The application's own statements lock tables in two different orders (the claim
     * query reads {@code tasks} then {@code jobs}; the reconciler updates {@code jobs} then reads {@code tasks}),
     * so whatever order a TRUNCATE uses, a live worker or scheduler can hold the table it needs next while waiting
     * for one it already has: PostgreSQL detects the deadlock and may abort the TRUNCATE (seen in CI in
     * {@code MultiInstanceIntegrationTest}). The application itself never takes ACCESS EXCLUSIVE locks, and its
     * lock modes do not conflict with each other, so this only affects test cleanup.
     *
     * <p>Here all locks are requested in one statement with NOWAIT: either every table is free and they are all
     * taken, or the statement fails at once and the rollback releases anything taken. The cleanup never waits while
     * holding a lock, so it cannot be part of a deadlock; it retries until the tables are free between two
     * background transactions.
     *
     * @param attempts incremented once per lock attempt (lets a test observe the retries)
     */
    static void truncateAll(DataSource dataSource, AtomicInteger attempts) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                while (true) {
                    attempts.incrementAndGet();
                    try {
                        statement.execute("LOCK TABLE " + ALL_TABLES + " IN ACCESS EXCLUSIVE MODE NOWAIT");
                        statement.execute("TRUNCATE " + ALL_TABLES + " CASCADE");
                        connection.commit();
                        return;
                    } catch (SQLException e) {
                        connection.rollback();
                        if (!LOCK_NOT_AVAILABLE.equals(e.getSQLState()) || System.nanoTime() > deadline) {
                            throw e;
                        }
                        Thread.sleep(1);    // yield to the transaction holding the lock; it ends in milliseconds
                    }
                }
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not empty the test database", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while emptying the test database", e);
        }
    }

    private static boolean useExternal() {
        return EXTERNAL_URL != null && !EXTERNAL_URL.isBlank();
    }

    private static PostgreSQLContainer<?> container() {
        if (container == null) {
            container = new PostgreSQLContainer<>("postgres:16-alpine")
                    .withCommand("postgres", "-c", "max_connections=200");
            container.start();
        }
        return container;
    }

    private static String envOr(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
