package com.batchforge.integration;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.batchforge.config.MockProviderProperties;
import com.batchforge.control.AdaptiveConcurrencyController;
import com.batchforge.provider.MockLlmProvider;
import com.batchforge.reliability.RetryService;
import com.batchforge.worker.Worker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests run against a real PostgreSQL 16.
 *
 * <p>By default a Testcontainers PostgreSQL is started (requires Docker). To use an existing database
 * instead (e.g. in CI or a sandbox without Docker), set {@code BATCHFORGE_TEST_DB_URL},
 * {@code BATCHFORGE_TEST_DB_USER} and {@code BATCHFORGE_TEST_DB_PASSWORD}. The tests TRUNCATE all tables.
 *
 * <p>Background workers and schedulers are disabled; tests drive {@link Worker#processNext} directly so
 * every interleaving is deterministic.
 */
@SpringBootTest(properties = {
        "batchforge.worker.enabled=false",
        "batchforge.retry.base-delay-ms=1",
        "batchforge.retry.max-delay-ms=2",
})
@AutoConfigureMockMvc
public abstract class AbstractIntegrationTest {

    protected static final String TEST_WORKER = "test-worker";

    private static final String EXTERNAL_URL = System.getenv("BATCHFORGE_TEST_DB_URL");
    private static final PostgreSQLContainer<?> POSTGRES;

    static {
        if (EXTERNAL_URL == null || EXTERNAL_URL.isBlank()) {
            POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
            POSTGRES.start();
        } else {
            POSTGRES = null;
        }
    }

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        if (POSTGRES != null) {
            registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
            registry.add("spring.datasource.username", POSTGRES::getUsername);
            registry.add("spring.datasource.password", POSTGRES::getPassword);
        } else {
            registry.add("spring.datasource.url", () -> EXTERNAL_URL);
            registry.add("spring.datasource.username", () -> envOr("BATCHFORGE_TEST_DB_USER", "batchforge"));
            registry.add("spring.datasource.password", () -> envOr("BATCHFORGE_TEST_DB_PASSWORD", "batchforge"));
        }
    }

    @Autowired
    protected JdbcTemplate jdbc;
    @Autowired
    protected MockMvc mvc;
    @Autowired
    protected ObjectMapper mapper;
    @Autowired
    protected MockLlmProvider mockProvider;
    @Autowired
    protected Worker worker;
    @Autowired
    protected AdaptiveConcurrencyController concurrencyController;
    @Autowired
    protected RetryService retryService;

    @BeforeEach
    void resetState() {
        jdbc.execute("TRUNCATE task_attempts, task_results, result_cache, tasks, jobs CASCADE");
        mockProvider.configure(mock(0, 0, 0, 0));
        concurrencyController.reset();
        retryService.reset();
    }

    /** jobs.running_tasks (the admission counter) must always equal the number of RUNNING task rows. */
    protected void assertRunningCounterConsistent(UUID jobId) {
        Integer counter = jdbc.queryForObject("SELECT running_tasks FROM jobs WHERE id = ?", Integer.class, jobId);
        org.assertj.core.api.Assertions.assertThat(counter.longValue()).isEqualTo(countTasks(jobId, "RUNNING"));
    }

    /** Mock with zero latency and the given failure profile. */
    protected static MockProviderProperties mock(double transientRate, double timeoutRate, double permanentRate,
                                                 double rateLimitPerSecond) {
        return new MockProviderProperties(42, 0, 0, rateLimitPerSecond, 5, transientRate, timeoutRate,
                permanentRate, 0);
    }

    protected static String jsonl(int count) {
        return IntStream.rangeClosed(1, count)
                .mapToObj(i -> "{\"id\":\"" + i + "\",\"prompt\":\"Explain topic number " + i + "\"}")
                .collect(Collectors.joining("\n"));
    }

    protected UUID submit(String jsonl, String... params) throws Exception {
        var request = multipart("/api/v1/jobs")
                .file(new MockMultipartFile("file", "prompts.jsonl", "application/x-ndjson",
                        jsonl.getBytes(StandardCharsets.UTF_8)));
        boolean hasBudget = false;
        for (int i = 0; i < params.length; i += 2) {
            request.param(params[i], params[i + 1]);
            hasBudget |= params[i].equals("maxBudgetUsd");
        }
        if (!hasBudget) {
            request.param("maxBudgetUsd", "100");
        }
        MvcResult result = mvc.perform(request).andExpect(status().isCreated()).andReturn();
        JsonNode body = mapper.readTree(result.getResponse().getContentAsString());
        return UUID.fromString(body.get("jobId").asText());
    }

    /** Runs the worker until nothing is claimable for a few consecutive polls (lets short backoffs elapse). */
    protected int drain() throws InterruptedException {
        int processed = 0;
        int idle = 0;
        while (idle < 5) {
            if (worker.processNext(TEST_WORKER)) {
                processed++;
                idle = 0;
            } else {
                idle++;
                Thread.sleep(20);
            }
            if (processed > 100_000) {
                throw new IllegalStateException("drain() did not converge");
            }
        }
        return processed;
    }

    protected String jobStatus(UUID jobId) {
        return jdbc.queryForObject("SELECT status FROM jobs WHERE id = ?", String.class, jobId);
    }

    protected long countTasks(UUID jobId, String status) {
        return jdbc.queryForObject("SELECT count(*) FROM tasks WHERE job_id = ? AND status = ?", Long.class,
                jobId, status);
    }

    protected BigDecimal jobMoney(UUID jobId, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM jobs WHERE id = ?", BigDecimal.class, jobId);
    }

    private static String envOr(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
