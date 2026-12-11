# Benchmark results (2026-12-11T17:29:03)

- Tasks per run: 1000; repeats: 3; dataset: `samples/prompts.jsonl`
- Mock provider: {"seed": 42, "latencyMeanMs": 200, "latencyJitterMs": 100, "rateLimitPerSecond": 10, "retryAfterMs": 1000, "transientErrorRate": 0.05, "timeoutRate": 0.02, "permanentErrorRate": 0.0, "timeoutMs": 1500}
- Cache disabled for every run. Values are means; ± is the sample standard deviation when repeat > 1.
- Completion time is measured by the benchmark client; runs where the server's clock disagreed by more than 2 s (machine sleep) are marked with ⚠.

## Steady provider limit: 10 req/s

| Scenario | Completion (s) | Tasks/s | 429s | Retries | Wasted attempts | Pauses | p95 latency (ms) | Spend ($) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Fixed 16, backoff + provider pause | 110.3 ± 0.3 | 9.07 ± 0.02 | 617 ± 2 | 690 ± 2 | 690 ± 2 | 617 ± 2 | 292.7 ± 0.5 | 0.2177 ± 0.0000 |
| AIMD, ceil + provider pause | 114.5 ± 0.5 | 8.73 ± 0.04 | 24 ± 2 | 97 ± 2 | 97 ± 2 | 24 ± 2 | 293.3 ± 0.6 | 0.2177 ± 0.0000 |
| AIMD rate + provider pause | 192.7 ± 0.2 | 5.19 ± 0.00 | 13 ± 1 | 86 ± 1 | 86 ± 1 | 13 ± 1 | 293.3 ± 0.6 | 0.2177 ± 0.0000 |
| AIMD rate | 108.4 ± 0.1 | 9.23 ± 0.01 | 21 ± 1 | 94 ± 1 | 94 ± 1 | 0 ± 0 | 293.0 ± 0.0 | 0.2177 ± 0.0000 |

## Provider limit drops 20 → 5 req/s after 40% of the job

| Scenario | Completion (s) | Tasks/s | 429s | Retries | Wasted attempts | Pauses | p95 latency (ms) | Spend ($) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Fixed 4 (tuned for 20 req/s) | 152.9 ± 0.1 | 6.54 ± 0.00 | 32,482 ± 795 | 32,555 ± 795 | 32,555 ± 795 | 0 ± 0 | 292.7 ± 0.6 | 0.2177 ± 0.0000 |
| AIMD, ceil + provider pause | 172.9 ± 3.3 | 5.78 ± 0.11 | 31 ± 1 | 104 ± 1 | 104 ± 1 | 31 ± 1 | 293.0 ± 0.0 | 0.2177 ± 0.0000 |
| AIMD rate + provider pause | 154.6 ± 1.1 | 6.47 ± 0.04 | 32 ± 1 | 105 ± 1 | 105 ± 1 | 32 ± 1 | 293.0 ± 0.0 | 0.2177 ± 0.0000 |
| AIMD rate | 151.1 ± 0.5 | 6.62 ± 0.02 | 47 ± 2 | 120 ± 2 | 120 ± 2 | 0 ± 0 | 293.3 ± 0.6 | 0.2177 ± 0.0000 |
