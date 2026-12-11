# Benchmark results (2026-12-11T18:56:34)

- Tasks per run: 1000; repeats: 3; dataset: `samples/prompts.jsonl`
- Mock provider: {"seed": 42, "latencyMeanMs": 200, "latencyJitterMs": 100, "rateLimitPerSecond": 10, "retryAfterMs": 1000, "transientErrorRate": 0.05, "timeoutRate": 0.02, "permanentErrorRate": 0.0, "timeoutMs": 1500}
- Cache disabled for every run. Values are means; ± is the sample standard deviation when repeat > 1.
- Completion time is measured by the benchmark client; runs where the server's clock disagreed by more than 2 s (machine sleep) are marked with ⚠.

## Steady provider limit: 10 req/s

| Scenario | Completion (s) | Tasks/s | 429s | Retries | Wasted attempts | Pauses | p95 latency (ms) | Spend ($) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| AIMD rate + provider pause | 110.2 ± 0.3 | 9.07 ± 0.02 | 16 ± 0 | 89 ± 0 | 89 ± 0 | 16 ± 0 | 293.4 ± 0.6 | 0.2177 ± 0.0000 |

## Provider limit drops 20 → 5 req/s after 40% of the job

| Scenario | Completion (s) | Tasks/s | 429s | Retries | Wasted attempts | Pauses | p95 latency (ms) | Spend ($) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| AIMD rate + provider pause | 163.4 ± 7.8 | 6.13 ± 0.29 | 19 ± 1 | 92 ± 1 | 92 ± 1 | 19 ± 1 | 294.3 ± 1.2 | 0.2177 ± 0.0000 |
