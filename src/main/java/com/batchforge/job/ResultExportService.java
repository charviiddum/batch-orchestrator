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
 * can be joined back to the dataset by {@code id} / {@code line}. Reads in keyset-paginated chunks, so memory
 * use does not grow with the job size.
 *
 * <pre>{"id":"7","line":7,"status":"SUCCEEDED","output":"...","error":null,"attempts":1,
 *  "usage":{"inputTokens":12,"outputTokens":80},"costUsd":0.000126,"fromCache":false,"input":{...}}</pre>
 */
@Service
public class ResultExportService {

    private static final int CHUNK = 1000;

    private record Row(int lineNo, String status, String inputJson, int attempts, String lastError, String content,
                       Integer inputTokens, Integer outputTokens, BigDecimal costUsd, Boolean fromCache) {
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
                        SELECT t.line_no, t.status, t.input_data::text AS input, t.attempt_count, t.last_error,
                               r.result->>'content' AS content, r.input_tokens, r.output_tokens,
                               r.actual_cost_usd, r.from_cache
                        FROM tasks t
                        LEFT JOIN task_results r ON r.task_id = t.id
                        WHERE t.job_id = ? AND t.line_no > ?
                        ORDER BY t.line_no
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
                        (Boolean) rs.getObject("from_cache")),
                jobId, afterLine, CHUNK);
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
            node.set("input", input);
            return mapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }
}
