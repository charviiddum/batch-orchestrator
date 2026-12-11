# Benchmark results (2026-12-11T14:34:58)

- Tasks per run: 1000; repeats: 3; dataset: `samples/prompts.jsonl`
- Mock provider: {"seed": 42, "latencyMeanMs": 200, "latencyJitterMs": 100, "rateLimitPerSecond": 10, "retryAfterMs": 1000, "transientErrorRate": 0.05, "timeoutRate": 0.02, "permanentErrorRate": 0.0, "timeoutMs": 1500}
- Cache disabled for every run. Values are means; ± is the sample standard deviation when repeat > 1.

## Steady provider limit: 10 req/s

| Scenario | Completion (s) | Tasks/s | 429s | Retries | Wasted attempts | p95 latency (ms) | Spend ($) |
|---|---:|---:|---:|---:|---:|---:|---:|
| Fixed 16, immediate retry | 106.8 ± 0.1 | 9.36 ± 0.01 | 74,574 ± 1,323 | 74,647 ± 1,323 | 74,647 ± 1,323 | 291.0 ± 0.0 | 0.2177 ± 0.0000 |
| Fixed 16, backoff + Retry-After | 108.9 ± 1.1 | 9.18 ± 0.09 | 45,780 ± 115 | 45,853 ± 115 | 45,853 ± 115 | 292.0 ± 0.0 | 0.2177 ± 0.0000 |
| Fixed 2 (hand-tuned) | 125.7 ± 0.1 | 7.96 ± 0.01 | 0 ± 0 | 73 ± 0 | 73 ± 0 | 294.0 ± 0.0 | 0.2177 ± 0.0000 |
| AIMD, floor rounding (v1) | 128.6 ± 3.1 | 7.78 ± 0.19 | 154 ± 131 | 227 ± 131 | 227 ± 131 | 294.0 ± 1.0 | 0.2177 ± 0.0000 |
| AIMD, ceil rounding | 108.6 ± 0.4 | 9.21 ± 0.04 | 1,539 ± 108 | 1,612 ± 108 | 1,612 ± 108 | 293.7 ± 0.5 | 0.2177 ± 0.0000 |

## Provider limit drops 20 → 5 req/s after 40% of the job

| Scenario | Completion (s) | Tasks/s | 429s | Retries | Wasted attempts | p95 latency (ms) | Spend ($) |
|---|---:|---:|---:|---:|---:|---:|---:|
| Fixed 4 (tuned for 20 req/s) | 164.8 ± 21.5 | 6.13 ± 0.74 | 32,995 ± 1,201 | 33,068 ± 1,201 | 33,068 ± 1,201 | 293.0 ± 0.0 | 0.2177 ± 0.0000 |
| AIMD, ceil rounding | 190.5 ± 49.1 | 5.46 ± 1.23 | 2,081 ± 704 | 2,154 ± 704 | 2,154 ± 704 | 294.0 ± 0.0 | 0.2177 ± 0.0000 |
