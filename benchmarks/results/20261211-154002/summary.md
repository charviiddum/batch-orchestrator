# Benchmark results (2026-12-11T15:40:02)

- Tasks per run: 1000; repeats: 3; dataset: `samples/prompts.jsonl`
- Mock provider: {"seed": 42, "latencyMeanMs": 200, "latencyJitterMs": 100, "rateLimitPerSecond": 10, "retryAfterMs": 1000, "transientErrorRate": 0.05, "timeoutRate": 0.02, "permanentErrorRate": 0.0, "timeoutMs": 1500}
- Cache disabled for every run. Values are means; ± is the sample standard deviation when repeat > 1.
- Completion time is measured by the benchmark client; runs where the server's clock disagreed by more than 2 s (machine sleep) are marked with ⚠.

## Steady provider limit: 10 req/s

| Scenario | Completion (s) | Tasks/s | 429s | Retries | Wasted attempts | Pauses | p95 latency (ms) | Spend ($) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Fixed 16, backoff + Retry-After | 108.0 ± 0.7 | 9.26 ± 0.06 | 44,786 ± 1,444 | 44,859 ± 1,444 | 44,859 ± 1,444 | 802 ± 801 | 291.4 ± 0.5 | 0.2177 ± 0.0000 |
| AIMD, ceil rounding | 109.8 ± 1.0 | 9.11 ± 0.08 | 986 ± 80 | 1,059 ± 80 | 1,059 ± 80 | 802 ± 801 | 293.0 ± 0.0 | 0.2177 ± 0.0000 |
| Fixed 16, backoff + provider pause | 110.8 ± 0.6 | 9.03 ± 0.05 | 617 ± 1 | 690 ± 1 | 690 ± 1 | 1,419 ± 802 | 292.7 ± 0.6 | 0.2177 ± 0.0000 |
| AIMD, ceil + provider pause | 115.1 ± 1.6 | 8.69 ± 0.12 | 25 ± 1 | 98 ± 1 | 98 ± 1 | 1,444 ± 802 | 293.4 ± 0.6 | 0.2177 ± 0.0000 |

## Provider limit drops 20 → 5 req/s after 40% of the job

| Scenario | Completion (s) | Tasks/s | 429s | Retries | Wasted attempts | Pauses | p95 latency (ms) | Spend ($) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Fixed 4 (tuned for 20 req/s) | 153.2 ± 0.9 | 6.53 ± 0.04 | 33,386 ± 310 | 33,459 ± 310 | 33,459 ± 310 | 1,444 ± 802 | 293.0 ± 0.0 | 0.2177 ± 0.0000 |
| AIMD, ceil rounding | 162.0 ± 2.1 | 6.17 ± 0.08 | 2,589 ± 219 | 2,662 ± 219 | 2,662 ± 219 | 1,444 ± 802 | 293.3 ± 0.6 | 0.2177 ± 0.0000 |
| Fixed 4 + provider pause | 166.6 ± 0.4 | 6.00 ± 0.01 | 128 ± 3 | 201 ± 3 | 201 ± 3 | 1,572 ± 800 | 293.3 ± 0.6 | 0.2177 ± 0.0000 |
| AIMD, ceil + provider pause | 175.0 ± 0.6 | 5.71 ± 0.02 | 31 ± 1 | 104 ± 1 | 104 ± 1 | 1,603 ± 801 | 293.0 ± 0.0 | 0.2177 ± 0.0000 |
