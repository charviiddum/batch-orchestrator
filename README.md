# BatchForge

[![CI](https://github.com/YOUR_GITHUB_USERNAME/batchforge/actions/workflows/ci.yml/badge.svg)](https://github.com/YOUR_GITHUB_USERNAME/batchforge/actions/workflows/ci.yml)

A fault-tolerant batch runner for LLM inference: Java 21, Spring Boot 3.5, PostgreSQL 16.

Give it a JSONL file of prompts and an OpenAI-compatible endpoint (OpenAI, vLLM, a local Ollama, ...). It runs
every prompt, survives crashes and restarts without paying twice for finished work, stays under a spending cap,
adapts its request rate to the provider's limits, and gives you back one JSONL line per input.

**Use it when** you have thousands of prompts (evaluations, labelling, synthetic data, backfills), want results
in minutes rather than a provider batch API's hours, run against a self-hosted model that has no batch API, or
need a hard budget cap and crash-safe progress. For a single big provider with no time pressure, that provider's
own batch API is usually cheaper.

## What it does

- **Durable queue in PostgreSQL**: tasks are claimed with `FOR UPDATE SKIP LOCKED`; any number of instances can
  share the queue (no Kafka/Redis; see [why](docs/architecture.md)).
- **Crash safety**: leases with heartbeats and fencing tokens; a killed worker's tasks are requeued, and a worker
  that lost its lease can never overwrite the new owner's result.
- **Retries that respect the provider**: jittered exponential backoff, dead-letter for poison inputs, and a 429's
  Retry-After pauses the whole client, not just the rejected request.
- **Adaptive rate control**: AIMD on the request rate with slow start finds the provider's limit and follows it
  when it changes. Three selectable modes (fixed, adaptive concurrency, adaptive rate), switchable at runtime.
- **Budget cap**: worst-case cost is reserved atomically before every call; jobs pause when the budget runs out
  and resume when it is raised.
- **Idempotent result cache**: identical requests (model + rendered prompt + parameters) are never paid for twice.
- **Observability**: per-job metrics (throughput, p50/p95/p99 latency, 429s, retries, spend), Micrometer gauges,
  and a JSONL export of every task's outcome.
- **Evidence**: 140+ tests against a real PostgreSQL, a crash demo, a 3-instance chaos test and reproducible
  benchmarks with every result written up, including the ones the design lost.

## Quick start (mock provider, no cost)

```bash
docker compose up --build -d
until curl -sf localhost:8080/api/v1/health; do sleep 2; done

JOB=$(curl -s -X POST localhost:8080/api/v1/jobs -F "file=@samples/prompts.jsonl" -F "maxBudgetUsd=5" \
      | sed -E 's/.*"jobId":"([^"]+)".*/\1/')
curl -s localhost:8080/api/v1/jobs/$JOB                     # progress
curl -s localhost:8080/api/v1/jobs/$JOB/metrics             # throughput, latency, 429s, spend
curl -s localhost:8080/api/v1/jobs/$JOB/results.jsonl > results.jsonl
```

## With a real model (free, local)

```bash
brew install ollama          # or download from ollama.com
ollama serve &               # skip if the Ollama app is already running
ollama pull llama3.2:1b

OPENAI_ENABLED=true docker compose up --build -d
JOB=$(curl -s -X POST localhost:8080/api/v1/jobs -F "file=@samples/prompts.jsonl" -F "model=llama3.2:1b" \
      -F "maxOutputTokens=64" -F "maxBudgetUsd=5" | sed -E 's/.*"jobId":"([^"]+)".*/\1/')
```

Any model name that does not start with `mock` goes to the OpenAI-compatible provider
(`OPENAI_BASE_URL`, default `http://host.docker.internal:11434/v1`; set `OPENAI_API_KEY` for hosted APIs).
Costs use `batchforge.pricing` (per model, USD per 1M tokens); local models get the default price, which makes
the budget a notional cap. Benchmarking a real model: [docs/experiments.md](docs/experiments.md#real-model).

## API

Base URL `http://localhost:8080/api/v1` · Swagger UI at `/swagger-ui.html`

| Method | Path | Purpose |
|---|---|---|
| POST | `/jobs` | create a job from a JSONL upload (multipart, fields below) |
| GET | `/jobs/{id}` | status and progress (counts computed from the tasks table) |
| GET | `/jobs/{id}/results.jsonl` | **export**: one line per input line, in order, failures included |
| GET | `/jobs/{id}/results` | successful results, paginated |
| GET | `/jobs/{id}/tasks?status=DEAD_LETTER` | tasks, paginated and filterable |
| GET | `/jobs/{id}/metrics` | throughput, latency percentiles, 429s, retries, outcomes, spend |
| POST | `/jobs/{id}/pause` · `/resume` | stop / restart claiming new tasks |
| POST | `/jobs/{id}/budget` | `{"maxBudgetUsd": 10}`; a budget-paused job resumes |
| GET/PUT | `/admin/concurrency` | mode `FIXED` / `ADAPTIVE` / `ADAPTIVE_RATE`, limit, rate, pause, latency threshold |
| GET/PUT | `/admin/retry`, `/admin/mock-provider`; POST `/admin/reset` | experiment controls (instance-local) |
| GET | `/health` | database check |

| Upload field | Default | Notes |
|---|---|---|
| `file` | required | JSONL, one JSON object per line; any invalid line rejects the upload with line numbers |
| `maxBudgetUsd` | required | job spend cap |
| `model` | `mock-gpt` | `mock*` uses the built-in mock; anything else the OpenAI-compatible provider |
| `promptTemplate` | `{{prompt}}` | `{{field}}` placeholders over each JSON line |
| `maxOutputTokens` | 256 | also the worst-case output used for budget reservations |
| `maxConcurrency` | 5 | strict per-job in-flight cap, across all instances |
| `maxAttempts` | 3 | for 5xx/timeouts (429s do not use attempts) |
| `temperature` | 0 | part of the cache key |
| `cacheEnabled` | true | reuse results of identical requests |

Export line format:

```json
{"id":"7","line":7,"status":"SUCCEEDED","output":"...","error":null,"attempts":1,
 "usage":{"inputTokens":12,"outputTokens":80},"costUsd":0.000126,"fromCache":false,"input":{"id":"7","prompt":"..."}}
```

## Running several instances

All coordination happens in PostgreSQL, so instances need no knowledge of each other.

```bash
docker compose down                         # the cluster uses port 8080 too
./scripts/chaos-multi-instance.sh           # 3 instances + nginx; kill -9 random instances mid-batch
```

The chaos script then checks the database: every task finished, none committed twice, one result per
succeeded task, no budget or concurrency slot leaked, no attempt left open. `MultiInstanceIntegrationTest` runs
two instances in CI on every push. Per-instance limits (adaptive rate, admin settings) are not shared; see
[limitations](docs/architecture.md#known-limitations).

## Tests and CI

```bash
mvn test                       # unit + integration tests; Testcontainers starts PostgreSQL (Docker required)
./scripts/smoke-test.sh        # builds the image, runs a job end to end through Docker Compose
./scripts/demo-crash-recovery.sh   # kill -9 the app mid-batch and watch it recover
```

GitHub Actions runs `mvn verify` and the smoke test on every push. Without Docker, point the tests at an empty
database: `BATCHFORGE_TEST_DB_URL=jdbc:postgresql://localhost:5432/batchforge_test mvn test` (they truncate it).

Highlights of what the tests prove:

| Test | Proves |
|---|---|
| `ConcurrencyAndBudgetIntegrationTest` | 8 racing threads: every task claimed once, budget never oversubscribed, per-job concurrency strict, reservation released exactly once when completion races the reaper |
| `WorkerProcessingIntegrationTest` | crash recovery, fencing rejects a zombie worker, ambiguous outcome resolved from cache without paying twice, retries, dead-letter, cache reuse, JSONL export |
| `MultiInstanceIntegrationTest` | two full instances share one queue, one leaves mid-job, no task committed twice |
| `AdaptiveConcurrencyControllerTest`, `ClientRateLimiterTest` | AIMD on concurrency and on rate: slow start, measured decrease, cooldowns, bounds, Retry-After pause |
| `WorkerPoolGateTest` | in-flight work follows the gate as it moves; the rate limiter paces calls but not idle polling |
| `JobApiIntegrationTest`, `AdaptiveConcurrencyAndMetricsIntegrationTest` | validation, 404s, pagination, pause/resume, metrics and admin API |

## Benchmarks

```bash
python3 -m venv .venv && source .venv/bin/activate && pip install -r benchmarks/requirements.txt
caffeinate -i python3 benchmarks/run_benchmark.py --only v3 --repeat 3     # macOS: keep the machine awake
```

Measured on a MacBook Air (1,000 tasks × 3 repeats, mock provider limited to 10 req/s, same session):

| Strategy | Completion | 429s per 1,000 tasks |
|---|---:|---:|
| Fixed 16, backoff, Retry-After per task | 108.0 s | 44,786 |
| Fixed 16, Retry-After pauses all dispatch | 110.8 s | 617 |
| AIMD on concurrency | 109.8 s | 986 |
| AIMD on concurrency + pause | 115.1 s | 25 |

- AIMD matched fixed concurrency 16 within 2% with 45× fewer 429s, and finished 13.7% faster than the limit
  calculated from the provider's published rate.
- Honouring Retry-After for the whole client cut 429s 39–261× for 3–9% more time.
- When the provider's limit dropped mid-run, a fixed limit beat AIMD-on-concurrency by ~6%: the ~1.2 slots
  needed cannot be expressed as an integer. **AIMD on the request rate** (the default now) was designed against
  that loss using a model calibrated on these runs; benchmark v3 measures it.

Methodology, all runs, charts, the calibrated simulator and caveats: [docs/experiments.md](docs/experiments.md).

## Design

[docs/architecture.md](docs/architecture.md) covers the state machine, the claim/lease/fencing protocol, the
budget invariant, the concurrency controllers and the limitations. In short:

- **PostgreSQL is the only source of truth.** Claim, cache lookup and budget reservation are one short
  transaction; no transaction stays open during a provider call.
- **Fencing.** Every claim bumps `lease_version`; all later writes for that attempt must match it.
- **No fake exactly-once.** An expired lease does not mean the provider call failed: the reaper charges the
  worst-case cost and retries, and a late success is still written to the cache.
- **The budget cap holds through reservations,** not because external spend is transactional.

## Configuration

Everything lives under `batchforge.*` in `src/main/resources/application.yml`: worker pool, leases, retry
backoff, concurrency mode and AIMD parameters, model prices and the mock provider's behaviour.
