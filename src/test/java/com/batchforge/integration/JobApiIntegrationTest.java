package com.batchforge.integration;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class JobApiIntegrationTest extends AbstractIntegrationTest {

    @Test
    void submitsJobAndPersistsAllTasksInOneTransaction() throws Exception {
        mvc.perform(multipart("/api/v1/jobs")
                        .file(file(jsonl(3)))
                        .param("model", "mock-gpt")
                        .param("maxBudgetUsd", "5.00")
                        .param("maxConcurrency", "4"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.totalTasks").value(3))
                .andExpect(jsonPath("$.duplicatesSkipped").value(0))
                .andExpect(jsonPath("$.maxBudgetUsd").value(5.00));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM jobs", Long.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tasks WHERE status = 'PENDING'", Long.class))
                .isEqualTo(3);
        assertThat(jdbc.queryForObject(
                "SELECT count(DISTINCT idempotency_key) FROM tasks WHERE length(idempotency_key) = 64",
                Long.class)).isEqualTo(3);
    }

    @Test
    void statusEndpointReportsAggregatedCounts() throws Exception {
        UUID jobId = submit(jsonl(5));

        mvc.perform(get("/api/v1/jobs/{id}", jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobId").value(jobId.toString()))
                .andExpect(jsonPath("$.totalTasks").value(5))
                .andExpect(jsonPath("$.pendingTasks").value(5))
                .andExpect(jsonPath("$.completedTasks").value(0))
                .andExpect(jsonPath("$.progressPercentage").value(0.0));
    }

    @Test
    void duplicateLinesWithinUploadAreCollapsed() throws Exception {
        String data = """
                {"id":"1","prompt":"same"}
                {"id":"2","prompt":"same"}
                {"id":"3","prompt":"different"}
                """;
        mvc.perform(multipart("/api/v1/jobs").file(file(data)).param("maxBudgetUsd", "1"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.totalTasks").value(2))
                .andExpect(jsonPath("$.duplicatesSkipped").value(1));
        assertThat(jdbc.queryForObject("SELECT line_no FROM task_aliases", Integer.class)).isEqualTo(2);
    }

    @Test
    void malformedJsonlIsRejectedWithLineNumbers() throws Exception {
        String data = """
                {"id":"1","prompt":"ok"}
                {not json}
                [1,2,3]
                {"id":"4"}
                """;
        mvc.perform(multipart("/api/v1/jobs").file(file(data)).param("maxBudgetUsd", "1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.details", hasSize(3)))
                .andExpect(jsonPath("$.details[0]", containsString("line 2")))
                .andExpect(jsonPath("$.details[1]", containsString("line 3")))
                .andExpect(jsonPath("$.details[2]", containsString("missing field 'prompt'")));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM jobs", Long.class)).isZero();
    }

    @Test
    void emptyDatasetIsRejected() throws Exception {
        mvc.perform(multipart("/api/v1/jobs").file(file("\n\n")).param("maxBudgetUsd", "1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Dataset is empty"));
        mvc.perform(multipart("/api/v1/jobs").file(file("")).param("maxBudgetUsd", "1"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void invalidParametersAreRejected() throws Exception {
        mvc.perform(multipart("/api/v1/jobs").file(file(jsonl(1)))
                        .param("maxBudgetUsd", "-1")
                        .param("maxConcurrency", "0")
                        .param("model", "gpt-unknown"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.details", hasSize(3)));

        mvc.perform(multipart("/api/v1/jobs").file(file(jsonl(1))))
                .andExpect(status().isBadRequest());
    }

    @Test
    void customPromptTemplateIsRendered() throws Exception {
        String data = """
                {"id":"1","topic":"indexes","level":"beginner"}
                """;
        UUID jobId = submit(data, "promptTemplate", "Explain {{topic}} to a {{level}}");
        assertThat(jdbc.queryForObject("SELECT prompt FROM tasks WHERE job_id = ?", String.class, jobId))
                .isEqualTo("Explain indexes to a beginner");
    }

    @Test
    void unknownJobReturns404() throws Exception {
        UUID missing = UUID.randomUUID();
        mvc.perform(get("/api/v1/jobs/{id}", missing)).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/jobs/{id}/tasks", missing)).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/jobs/{id}/results", missing)).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/jobs/{id}/pause", missing)).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/jobs/{id}", "not-a-uuid")).andExpect(status().isBadRequest());
    }

    @Test
    void tasksArePaginatedAndFilterable() throws Exception {
        UUID jobId = submit(jsonl(25));

        mvc.perform(get("/api/v1/jobs/{id}/tasks", jobId).param("page", "1").param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(10)))
                .andExpect(jsonPath("$.items[0].lineNo").value(11))
                .andExpect(jsonPath("$.items[0].externalId").value("11"))
                .andExpect(jsonPath("$.totalItems").value(25));

        mvc.perform(get("/api/v1/jobs/{id}/tasks", jobId).param("status", "SUCCEEDED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(0)))
                .andExpect(jsonPath("$.totalItems").value(0));
    }

    @Test
    void pauseAndResumeFollowTheStateMachine() throws Exception {
        UUID jobId = submit(jsonl(3));

        mvc.perform(post("/api/v1/jobs/{id}/pause", jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAUSED"));
        // Paused jobs are never claimed.
        assertThat(drain()).isZero();

        mvc.perform(post("/api/v1/jobs/{id}/pause", jobId)).andExpect(status().isConflict());
        mvc.perform(post("/api/v1/jobs/{id}/resume", jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RUNNING"));
        mvc.perform(post("/api/v1/jobs/{id}/resume", jobId)).andExpect(status().isConflict());
    }

    @Test
    void healthEndpointChecksDatabase() throws Exception {
        mvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.database").value("UP"));
    }

    private static MockMultipartFile file(String content) {
        return new MockMultipartFile("file", "prompts.jsonl", "application/x-ndjson",
                content.getBytes(StandardCharsets.UTF_8));
    }
}
