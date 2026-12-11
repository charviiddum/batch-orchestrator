package com.batchforge.reliability;

import java.math.BigDecimal;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ResultCacheRepository {

    public record CachedResult(String resultJson, int inputTokens, int outputTokens, BigDecimal actualCostUsd) {
    }

    private final JdbcTemplate jdbc;

    public ResultCacheRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<CachedResult> find(String idempotencyKey) {
        return jdbc.query("""
                        SELECT result::text AS result, input_tokens, output_tokens, actual_cost_usd
                        FROM result_cache WHERE idempotency_key = ?
                        """,
                (rs, n) -> new CachedResult(rs.getString("result"), rs.getInt("input_tokens"),
                        rs.getInt("output_tokens"), rs.getBigDecimal("actual_cost_usd")),
                idempotencyKey).stream().findFirst();
    }

    /** First writer wins; a concurrent duplicate is silently ignored. */
    public void insertIfAbsent(String idempotencyKey, String resultJson, int inputTokens, int outputTokens,
                               BigDecimal actualCostUsd) {
        jdbc.update("""
                        INSERT INTO result_cache (idempotency_key, result, input_tokens, output_tokens, actual_cost_usd)
                        VALUES (?, ?::jsonb, ?, ?, ?)
                        ON CONFLICT (idempotency_key) DO NOTHING
                        """,
                idempotencyKey, resultJson, inputTokens, outputTokens, actualCostUsd);
    }
}
