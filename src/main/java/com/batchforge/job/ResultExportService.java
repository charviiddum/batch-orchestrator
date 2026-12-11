package com.batchforge.job;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import com.batchforge.common.NotFoundException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Streams a job's outcome as JSONL: one line per input line, in input order, including failures, so the output
 * can be joined back to the dataset by {@code id} / {@code line}. A line whose request was identical to an
 * earlier line shares that line's outcome ({@code duplicateOfLine}) and costs 0: the provider was called once.
 * Reads in keyset-paginated chunks, so memory use does not grow with the job size.
 *
 * <pre>{"id":"7","line":7,"status":"SUCCEEDED","output":"...","error":null,"attempts":1,
 *  "usage":{"inputTokens":12,"outputTokens":80},"costUsd":0.000126,"fromCache":false,"duplicateOfLine":null,
 *  "input":{...}}</pre>
 */
@Service
public class ResultExportService {

    private static final int CHUNK = 1000;

    private record Row(int lineNo, String status, String inputJson, int attempts, String lastError, String content,
                       Integer inputTokens, Integer outputTokens, BigDecimal costUsd, Boolean fromCache,
                       Integer duplicateOf) {
    }

    private final JdbcTemplate jdbc;
    private final JobRepository jobs;
    private final ObjectMapper mapper;

    public ResultExportService(JdbcTemplate jdbc, JobRepository jobs, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.mapper = mapper;
    }

    /** @throws NotFoundException if the job does not exist (checked before anything is written) */
    public void requireJob(UUID jobId) {
        if (jobs.findById(jobId).isEmpty()) {
            throw new NotFoundException("Job " + jobId + " not found");
        }
    }

    public void writeJsonl(UUID jobId, OutputStream out) throws IOException {
        int afterLine = 0;
        while (true) {
            List<Row> rows = page(jobId, afterLine);
            for (Row row : rows) {
                out.write(toLine(row).getBytes(StandardCharsets.UTF_8));
                out.write('\n');
            }
            out.flush();
            if (rows.size() < CHUNK) {
                return;
            }
            afterLine = rows.get(rows.size() - 1).lineNo();
        }
    }

    private List<Row> page(UUID jobId, int afterLine) {
        return jdbc.query("""
                        SELECT x.line_no, t.status, x.input, t.attempt_count, t.last_error,
                               r.result->>'content' AS content, r.input_tokens, r.output_tokens,
                               CASE WHEN x.duplicate_of IS NULL THEN r.actual_cost_usd ELSE 0 END AS actual_cost_usd,
                               r.from_cache, x.duplicate_of
                        FROM (SELECT t.id AS task_id, t.line_no, t.input_data::text AS input,
                                     NULL::int AS duplicate_of
                              FROM tasks t
                              WHERE t.job_id = ? AND t.line_no > ?
                              UNION ALL
                              SELECT a.task_id, a.line_no, a.input_data::text, ct.line_no
                              FROM task_aliases a
                              JOIN tasks ct ON ct.id = a.task_id
                              WHERE a.job_id = ? AND a.line_no > ?) x
                        JOIN tasks t ON t.id = x.task_id
                        LEFT JOIN task_results r ON r.task_id = t.id
                        ORDER BY x.line_no
                        LIMIT ?
                        """,
                (rs, n) -> new Row(
                        rs.getInt("line_no"),
                        rs.getString("status"),
                        rs.getString("input"),
                        rs.getInt("attempt_count"),
                        rs.getString("last_error"),
                        rs.getString("content"),
                        (Integer) rs.getObject("input_tokens"),
                        (Integer) rs.getObject("output_tokens"),
                        rs.getBigDecimal("actual_cost_usd"),
                        (Boolean) rs.getObject("from_cache"),
                        (Integer) rs.getObject("duplicate_of")),
                jobId, afterLine, jobId, afterLine, CHUNK);
    }

    private String toLine(Row row) {
        try {
            ObjectNode node = mapper.createObjectNode();
            ObjectNode input = (ObjectNode) mapper.readTree(row.inputJson());
            node.set("id", input.get("id"));
            node.put("line", row.lineNo());
            node.put("status", row.status());
            node.put("output", row.content());
            node.put("error", "SUCCEEDED".equals(row.status()) ? null : row.lastError());
            node.put("attempts", row.attempts());
            if (row.inputTokens() != null) {
                ObjectNode usage = node.putObject("usage");
                usage.put("inputTokens", row.inputTokens());
                usage.put("outputTokens", row.outputTokens());
            } else {
                node.putNull("usage");
            }
            node.put("costUsd", row.costUsd());
            node.put("fromCache", row.fromCache());
            node.put("duplicateOfLine", row.duplicateOf());
            node.set("input", input);
            return mapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }
}
