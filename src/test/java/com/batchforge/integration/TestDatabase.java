package com.batchforge.integration;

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
