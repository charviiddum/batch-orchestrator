# BatchForge

A fault-tolerant LLM batch-inference orchestrator: Java 21, Spring Boot 3.5, PostgreSQL 16.

Upload a JSONL file of prompts. BatchForge stores every task in PostgreSQL, runs them through concurrent
workers that claim with `FOR UPDATE SKIP LOCKED` and hold fenced leases, retries transient failures with
jittered backoff, dead-letters poison inputs, caches results by SHA-256 request fingerprint, enforces a
per-job spend cap with transactional reservations, and recovers from worker crashes.

Everything runs locally at no cost: the default provider is a configurable mock LLM. Real inference is
optional through any OpenAI-compatible endpoint, for example a local [Ollama](https://ollama.com).

## Status

| Phase | Scope | State |
|---|---|---|
| 1 | Project, schema, Docker, health | ✅ implemented |
| 2 | Job submission, JSONL validation, status/tasks/results APIs | ✅ implemented |
| 3 | Worker pool, SKIP LOCKED claiming, leases, heartbeat, mock provider | ✅ implemented |
| 4 | Idempotency, result cache, retries, error classification, lease recovery | ✅ implemented |
| 6 | Budget reservation / settlement / pause / resume | ✅ implemented (needed by the claim transaction) |
| 5 | Strict per-job concurrency + AIMD adaptive concurrency controller | ✅ implemented |
| 7 | Metrics endpoint + admin controls (concurrency mode, retry strategy, mock behaviour) | ✅ implemented |
| 8 | Benchmark runner: fixed vs adaptive, steady and step-change provider limits | ✅ implemented ([docs/experiments.md](docs/experiments.md)); results pending a run |

## Quick start

```bash
docker compose up --build
```

```bash
# submit
curl -X POST http://localhost:8080/api/v1/jobs \
  -F "file=@samples/prompts.jsonl" \
  -F "model=mock-gpt" \
  -F "maxBudgetUsd=5.00" \
  -F "maxConcurrency=8"

# progress
curl http://localhost:8080/api/v1/jobs/{jobId}

# results / tasks (paginated; tasks can be filtered by status)
curl "http://localhost:8080/api/v1/jobs/{jobId}/results?page=0&size=20"
curl "http://localhost:8080/api/v1/jobs/{jobId}/tasks?status=DEAD_LETTER"

# control
curl -X POST http://localhost:8080/api/v1/jobs/{jobId}/pause
curl -X POST http://localhost:8080/api/v1/jobs/{jobId}/resume
curl -X POST http://localhost:8080/api/v1/jobs/{jobId}/budget \
  -H 'Content-Type: application/json' -d '{"maxBudgetUsd": 10}'
```

```bash
# metrics: throughput, avg/p50/p95/p99 latency, 429s, retries, outcomes, spend, current concurrency
curl http://localhost:8080/api/v1/jobs/{jobId}/metrics

# runtime controls (no restart; instance-local; disable with batchforge.admin.enabled=false)
curl http://localhost:8080/api/v1/admin/concurrency
curl -X PUT http://localhost:8080/api/v1/admin/concurrency -H 'Content-Type: application/json' \
  -d '{"mode":"FIXED","limit":10}'            # or {"mode":"ADAPTIVE"}
curl -X PUT http://localhost:8080/api/v1/admin/mock-provider -H 'Content-Type: application/json' \
  -d '{"seed":42,"latencyMeanMs":200,"latencyJitterMs":100,"rateLimitPerSecond":10,"retryAfterMs":1000,
       "transientErrorRate":0.05,"timeoutRate":0.02,"permanentErrorRate":0,"timeoutMs":1500}'
curl -X PUT http://localhost:8080/api/v1/admin/retry -H 'Content-Type: application/json' \
  -d '{"baseDelayMs":1000,"maxDelayMs":30000,"honorRetryAfter":true}'
curl -X POST http://localhost:8080/api/v1/admin/reset   # back to application.yml settings
```

Swagger UI: http://localhost:8080/swagger-ui.html

Crash-recovery demo (SIGKILLs the app mid-batch, restarts it, and waits for completion):

```bash
./scripts/demo-crash-recovery.sh
```

### Submission parameters (multipart form)

| Field | Required | Default | Notes |
|---|---|---|---|
| `file` | yes | | JSONL; one JSON object per line |
| `maxBudgetUsd` | yes | | job spend cap |
| `model` | | `mock-gpt` | `mock*` → mock provider; others need the OpenAI-compatible provider |
| `promptTemplate` | | `{{prompt}}` | `{{field}}` placeholders over each JSON line |
| `maxConcurrency` | | 5 | per-job in-flight cap |
| `maxAttempts` | | 3 | retries for 5xx/timeouts (429s don't count) |
| `maxOutputTokens` | | 256 | also the worst-case output used for budget reservations |
| `temperature` | | 0 | part of the idempotency key |
| `cacheEnabled` | | true | reuse results of identical requests |
| `name` | | | free text |

Any invalid line rejects the whole upload with line-numbered errors. Duplicate requests within one upload
are collapsed and reported as `duplicatesSkipped`.

## Running the tests

Integration tests use a real PostgreSQL. By default they start one with **Testcontainers** (Docker required):

```bash
mvn test
```

(Testcontainers is pinned to 1.21.4, the first 1.x release that works with Docker Engine 29 / recent Docker Desktop.)

To use an existing database instead (no Docker), point the tests at an **empty** database; they truncate every table:

```bash
BATCHFORGE_TEST_DB_URL=jdbc:postgresql://localhost:5432/batchforge_test \
BATCHFORGE_TEST_DB_USER=batchforge BATCHFORGE_TEST_DB_PASSWORD=batchforge \
mvn test
```

What the suite covers:

| Test | Proves |
|---|---|
| `ConcurrencyAndBudgetIntegrationTest.concurrentWorkersNeverClaimTheSameTask` | 8 threads × 200 tasks: every task is claimed exactly once |
| `…concurrentReservationsNeverOversubscribeTheBudget` | 8 racing threads reserve exactly what the budget allows |
| `…reservationIsReleasedExactlyOnceWhenCompletionRacesTheReaper` | each task has exactly one winner; no leaked or double-released reservations |
| `…budgetExhaustionPausesJobAndBudgetIncreaseResumesIt` | `PAUSED_BUDGET`, spend ≤ cap, and resume after a budget increase |
| `WorkerProcessingIntegrationTest.crashedWorkerLeaseIsRecoveredAndTaskCompletes` | expired lease → requeued → completed on attempt 2 |
| `…zombieWorkerCannotCommitAfterLosingLease` | fencing token rejects the stale worker's heartbeat and result |
| `…ambiguousOutcomeIsResolvedFromCacheWithoutPayingTwice` | a late success is cached and the retry costs no second provider call |
| `…retriesAreExhaustedIntoDeadLetter`, `…poisonInputsGoStraightToDeadLetter` | retry limits and terminal errors |
| `…resubmittingIdenticalJobIsServedFromCache` | an identical resubmission makes zero provider calls and costs $0 |
| `WorkerPoolEndToEndTest` | real background pool, heartbeat, reaper and reconciler with injected failures |
| `JobApiIntegrationTest` | validation (malformed or empty JSONL, bad parameters), 404s, pagination, pause/resume |
| `…perJobConcurrencyLimitIsStrictUnderConcurrentClaimers` | 8 racing threads, `maxConcurrency=3`: exactly 3 claims |
| `AdaptiveConcurrencyControllerTest` | halve on 429 once per cooldown, +1 per healthy window, ×0.75 on slow windows, bounds, FIXED mode, FLOOR vs CEIL rounding |
| `AdaptiveConcurrencyAndMetricsIntegrationTest` | provider 429s lower the live limit; metrics endpoint; Retry-After causes no busy polling; admin API |
| `WorkerPoolGateTest` | in-flight work tracks the gate limit as it moves 3 → 8 → 2 |

## Benchmark

```bash
docker compose down -v && docker compose up --build -d
python3 -m venv .venv && source .venv/bin/activate && pip install -r benchmarks/requirements.txt
python3 benchmarks/run_benchmark.py --tasks 300
```

Measured on a MacBook Air (1,000 tasks × 3 repeats, mock provider limited to 10 req/s). Same session for all rows:

| Strategy | Completion | 429s per 1,000 tasks |
|---|---:|---:|
| Fixed 16, backoff, Retry-After per task | 108.0 s | 44,786 |
| Fixed 16, backoff, Retry-After pauses all dispatch | 110.8 s | 617 |
| AIMD adaptive | 109.8 s | 986 |
| **AIMD adaptive + Retry-After pauses all dispatch** (default) | **115.1 s** | **25** |

- The adaptive controller matched fixed concurrency 16's speed (within 2%) with 45× fewer 429s, and in v1
  finished 13.7% faster than the limit calculated from the provider's published rate.
- Honouring Retry-After for the whole client instead of only the rejected request cut 429s 39–261× for 3–9%
  more completion time. With both, rejections fell from 44,786 to 25 per 1,000 tasks.
- When the provider's limit dropped mid-run, a fixed limit finished ~6% faster than adaptive (the needed ~1.2
  slots cannot be expressed as an integer limit).

Full methodology, both benchmark runs, charts and caveats: [docs/experiments.md](docs/experiments.md).

## Design

See [docs/architecture.md](docs/architecture.md) for the state machine, the claim/lease/fencing protocol,
the budget table and the limitations. The short version:

- **PostgreSQL is the only source of truth.** Workers keep no authoritative state in memory.
- **Short transactions.** Claim, cache lookup and budget reservation happen in one transaction; the result
  commit is another. No transaction stays open during a provider call.
- **Fencing.** Every claim bumps `lease_version`. All later writes for that attempt must match it.
- **No fake exactly-once.** An expired lease doesn't mean the provider call failed. The reaper charges the
  attempt's worst-case cost and retries, and a late success is still written to the cache.
- **Budget cap through reservations.** The cap holds because pre-request reservations are atomic and bounded,
  not because external spend is transactional.

## Real inference (optional, free)

```bash
ollama pull llama3.2:1b
OPENAI_ENABLED=true OPENAI_BASE_URL=http://host.docker.internal:11434/v1 docker compose up --build
curl -X POST http://localhost:8080/api/v1/jobs -F "file=@samples/small.jsonl" \
  -F "model=llama3.2:1b" -F "maxBudgetUsd=1"
```

Local models are priced with `batchforge.pricing.default-price`; set per-model prices in `application.yml`.

## Configuration

Everything lives under `batchforge.*` in `src/main/resources/application.yml`: worker pool size, initial
concurrency, lease/heartbeat/reaper intervals, retry backoff, model prices and the mock provider's failure
profile (latency, 429 rate limit, transient/timeout/permanent error rates and seed).
