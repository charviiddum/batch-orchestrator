# Benchmark results (2026-12-11T14:04:01)

- Tasks per run: 300; repeats: 1; dataset: `samples/prompts.jsonl`
- Mock provider: {"seed": 42, "latencyMeanMs": 200, "latencyJitterMs": 100, "rateLimitPerSecond": 10, "retryAfterMs": 1000, "transientErrorRate": 0.05, "timeoutRate": 0.02, "permanentErrorRate": 0.0, "timeoutMs": 1500}
- Cache disabled for every run. Values are means; ± is the sample standard deviation when repeat > 1.

## Steady provider limit: 10 req/s

| Scenario | Completion (s) | Tasks/s | 429s | Retries | Wasted attempts | p95 latency (ms) | Spend ($) |
|---|---:|---:|---:|---:|---:|---:|---:|
| Fixed 16, immediate retry | 31.1 | 9.65 | 23,444 | 23,461 | 23,461 | 290.0 | 0.0640 |
| Fixed 16, backoff + Retry-After | 32.3 | 9.29 | 4,111 | 4,128 | 4,128 | 291.1 | 0.0640 |
| Fixed 2 (hand-tuned) | 38.2 | 7.86 | 0 | 17 | 17 | 292.0 | 0.0640 |
| AIMD, floor rounding (v1) | 40.0 | 7.51 | 11 | 28 | 28 | 294.0 | 0.0640 |
| AIMD, ceil rounding | 33.1 | 9.07 | 643 | 660 | 660 | 292.0 | 0.0640 |

## Provider limit drops 20 → 5 req/s after 40% of the job

| Scenario | Completion (s) | Tasks/s | 429s | Retries | Wasted attempts | p95 latency (ms) | Spend ($) |
|---|---:|---:|---:|---:|---:|---:|---:|
| Fixed 4 (tuned for 20 req/s) | 44.8 | 6.69 | 2,249 | 2,266 | 2,266 | 292.1 | 0.0640 |
| AIMD, ceil rounding | 46.9 | 6.39 | 1,075 | 1,092 | 1,092 | 291.1 | 0.0640 |
