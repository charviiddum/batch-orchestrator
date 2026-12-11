# Benchmark results (2026-12-11T19:57:23)

- Tasks per run: 100; repeats: 2; dataset: `samples/prompts.jsonl`
- Real model `llama3.2:1b` through the OpenAI-compatible provider
- Cache disabled for every run. Values are means; ± is the sample standard deviation when repeat > 1.
- Completion time is measured by the benchmark client; runs where the server's clock disagreed by more than 2 s (machine sleep) are marked with ⚠.

## Real model: llama3.2:1b (max 64 output tokens)

| Scenario | Completion (s) | Tasks/s | 429s | Retries | Wasted attempts | Pauses | p95 latency (ms) | Spend ($) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Fixed 1 | 138.7 ± 0.3 | 0.72 ± 0.00 | 0 ± 0 | 0 ± 0 | 0 ± 0 | 0 ± 0 | 1,547.1 ± 50.3 | 0.0115 ± 0.0000 |
| Fixed 4 | 135.0 ± 1.8 | 0.74 ± 0.01 | 0 ± 0 | 0 ± 0 | 0 ± 0 | 0 ± 0 | 5,674.4 ± 168.9 | 0.0115 ± 0.0000 |
| Fixed 16 | 134.6 ± 1.0 | 0.74 ± 0.01 | 0 ± 0 | 0 ± 0 | 0 ± 0 | 0 ± 0 | 22,198.7 ± 773.5 | 0.0115 ± 0.0000 |
| AIMD concurrency | 136.1 ± 1.9 | 0.73 ± 0.01 | 0 ± 0 | 0 ± 0 | 0 ± 0 | 0 ± 0 | 2,850.9 ± 70.4 | 0.0115 ± 0.0000 |
| AIMD rate | 146.1 ± 4.6 | 0.68 ± 0.02 | 0 ± 0 | 0 ± 0 | 0 ± 0 | 0 ± 0 | 5,664.8 ± 286.1 | 0.0115 ± 0.0000 |
