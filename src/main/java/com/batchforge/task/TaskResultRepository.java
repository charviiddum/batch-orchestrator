package com.batchforge.task;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class TaskResultRepository {

    private final JdbcTemplate jdbc;

    public TaskResultRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID taskId, String resultJson, int inputTokens, int outputTokens, BigDecimal actualCostUsd,
                       String providerRequestId, boolean fromCache) {
        jdbc.update("""
                        INSERT INTO task_results (task_id, result, input_tokens, output_tokens, actual_cost_usd,
                                                  provider_request_id, from_cache)
                        VALUES (?, ?::jsonb, ?, ?, ?, ?, ?)
                        """,
                taskId, resultJson, inputTokens, outputTokens, actualCostUsd, providerRequestId, fromCache);
    }

    public List<ResultView> findPage(UUID jobId, int limit, long offset) {
        return jdbc.query("""
                        SELECT r.task_id, t.line_no, t.input_data->>'id' AS external_id,
                               r.result->>'content' AS content, r.input_tokens, r.output_tokens,
                               r.actual_cost_usd, r.from_cache, r.provider_request_id, r.completed_at
                        FROM task_results r
                        JOIN tasks t ON t.id = r.task_id
                        WHERE t.job_id = ?
                        ORDER BY t.line_no
                        LIMIT ? OFFSET ?
                        """,
                (rs, n) -> new ResultView(
                        rs.getObject("task_id", UUID.class),
                        rs.getInt("line_no"),
                        rs.getString("external_id"),
                        rs.getString("content"),
                        rs.getInt("input_tokens"),
                        rs.getInt("output_tokens"),
                        rs.getBigDecimal("actual_cost_usd"),
                        rs.getBoolean("from_cache"),
                        rs.getString("provider_request_id"),
                        rs.getObject("completed_at", OffsetDateTime.class)),
                jobId, limit, offset);
    }

    public long count(UUID jobId) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM task_results r JOIN tasks t ON t.id = r.task_id WHERE t.job_id = ?
                """, Long.class, jobId);
    }
}
