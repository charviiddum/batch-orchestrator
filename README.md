# LLM Batch Orchestrator

[![CI](https://github.com/charviiddum/batch-forge/actions/workflows/ci.yml/badge.svg)](https://github.com/charviiddum/batch-forge/actions/workflows/ci.yml)

Batch Orchestrator runs large batches of prompts through a language model. You upload a JSONL file with one prompt per line and set a spending limit. Batch Orchestrator sends the prompts to any OpenAI-compatible API (OpenAI, vLLM, or a model running locally in Ollama), and when the batch is finished you download a JSONL file with one result per input line, failures included.

It is built to keep going when things break. If the process crashes halfway through, another one picks up the remaining prompts, and prompts that already finished are not sent again. It never spends more than the limit you set, and it adjusts how fast it sends requests to whatever the provider will accept.

**Tech stack:** Java 21, Spring Boot 3.5 and PostgreSQL 16. PostgreSQL is the only infrastructure it needs.

## When it's useful

Batch Orchestrator is meant for jobs of thousands of prompts: model evaluations, labelling, generating synthetic data, or backfilling a column of a database. It fits when you want the results in minutes rather than waiting on a provider's batch API, when your model is self-hosted and has no batch API, or when you need a hard limit on spend. If you use a single hosted provider and can wait, that provider's own batch API is usually cheaper.

## How it works

Each prompt becomes a row in a `tasks` table in PostgreSQL. Worker threads pick up tasks with `SELECT ... FOR UPDATE SKIP LOCKED`, which lets many threads, or many copies of the app, take work from the same table without two of them ever getting the same task. PostgreSQL serves as the queue, the budget ledger and the result cache, so there is no Kafka or Redis to run.

A worker that picks up a task holds a 30-second lease on it and renews the lease every 10 seconds while the model call is in progress. If the worker dies, the lease runs out and another worker retries the task. Every lease carries a version number that each write must match, so a worker that was given up for dead and comes back late cannot overwrite the newer result.

Before each call, Batch Orchestrator reserves the most that request could cost (its estimated prompt tokens plus the maximum output tokens) against the job's budget. The check and the reservation happen in one database statement, so many workers running at once still cannot push spending past the limit. When the budget runs out, the job pauses until you raise it.

Failed calls are retried with exponential backoff. Rate-limit errors (HTTP 429) don't count against a task's attempts; other errors do. A task that runs out of attempts, or that the provider rejects as invalid, is marked as failed and still appears in the results. Identical requests (same model, prompt and settings) are sent to the provider once and answered from a cache after that.

Batch Orchestrator also decides how fast to send requests. By default it starts at 5 requests per second, speeds up while the provider keeps accepting them, and slows down sharply when it gets 429s or slow responses. This pattern is called AIMD (additive increase, multiplicative decrease), the same idea TCP uses to share a network link. Two other modes are available: a fixed number of requests at a time, and AIMD on the number of requests in flight, which works better for self-hosted models.

[docs/architecture.md](docs/architecture.md) explains each of these in detail.

## Quick start

This uses the built-in mock provider, which behaves like a rate-limited API but costs nothing and needs no key. You need Docker.

```bash
docker compose up --build -d
until curl -sf localhost:8080/api/v1/health; do sleep 2; done
JOB=$(curl -s -X POST localhost:8080/api/v1/jobs -F "file=@samples/prompts.jsonl" -F "maxBudgetUsd=5" | sed -E 's/.*"jobId":"([^"]+)".*/\1/')
curl -s localhost:8080/api/v1/jobs/$JOB
```

The last command shows the job's progress. Once it has finished, fetch its metrics and download the results:

```bash
curl -s localhost:8080/api/v1/jobs/$JOB/metrics
curl -s localhost:8080/api/v1/jobs/$JOB/results.jsonl > results.jsonl
```

## Using a real model

The simplest free option is a small model in [Ollama](https://ollama.com) on your own machine:

```bash
brew install ollama
brew services start ollama
ollama pull llama3.2:1b
OPENAI_ENABLED=true docker compose up --build -d
```

Then submit a job with `-F "model=llama3.2:1b" -F "maxOutputTokens=64"` added to the upload command above.

Model names starting with `mock` go to the mock provider. Any other name goes to the OpenAI-compatible endpoint set in `OPENAI_BASE_URL`, which defaults to Ollama on the host machine (`http://host.docker.internal:11434/v1`). For a hosted API, also set `OPENAI_API_KEY`. Costs come from the per-model prices in `application.yml`; a local model gets the default price, so its budget is only notional.

For a self-hosted model, switch to the concurrency-based mode with a latency target:

```bash
curl -s -X PUT localhost:8080/api/v1/admin/concurrency -H "Content-Type: application/json" -d '{"mode":"ADAPTIVE","latencyThresholdMs":2000}'
```

With Llama 3.2 1B on a MacBook Air, this mode finished within 1.1% of the fastest fixed setting, and 95% of its requests completed within 2.9 seconds, against 22 seconds for that fixed setting. The default rate-based mode was 8.5% slower on that server. [docs/experiments.md](docs/experiments.md#real-model) has the details.

## Input

Upload a JSONL file where every line is a JSON object. By default its `prompt` field is sent to the model; with `promptTemplate` you can build the prompt from other fields, for example `Summarise: {{text}}`. If any line is invalid, the whole upload is rejected with the line numbers that need fixing.

| Upload field | Default | Meaning |
|---|---|---|
| `file` | required | the JSONL file |
| `maxBudgetUsd` | required | spending limit for the job |
| `model` | `mock-gpt` | model name, see above |
| `promptTemplate` | `{{prompt}}` | how to build each prompt from the line's fields |
| `maxOutputTokens` | 256 | output limit per request, also used to reserve budget |
| `maxConcurrency` | 5 | most requests this job may have in flight at once, across all instances |
| `maxAttempts` | 3 | attempts per task for server errors and timeouts (429s don't count) |
| `temperature` | 0 | sampling temperature, part of the cache key |
| `cacheEnabled` | true | reuse results of identical earlier requests |

## Output

`GET /api/v1/jobs/{id}/results.jsonl` returns one line per input line, in the original order:

```json
{"id":"7","line":7,"status":"SUCCEEDED","output":"...","error":null,"attempts":1,
 "usage":{"inputTokens":12,"outputTokens":80},"costUsd":0.000126,"fromCache":false,"duplicateOfLine":null,
 "input":{"id":"7","prompt":"..."}}
```

`status` is `SUCCEEDED` or `DEAD_LETTER` (failed for good, with the reason in `error`). If the same request appears more than once in a file, it is sent once; the later copies get their own output line with `duplicateOfLine` pointing at the first one and a cost of 0.

## API

Base URL `http://localhost:8080/api/v1`. Interactive docs are at `/swagger-ui.html`.

| Method | Path | What it does |
|---|---|---|
| POST | `/jobs` | create a job from a JSONL upload |
| GET | `/jobs/{id}` | job status and progress |
| GET | `/jobs/{id}/results.jsonl` | download all results, one per input line |
| GET | `/jobs/{id}/results` | successful results, paginated |
| GET | `/jobs/{id}/tasks?status=DEAD_LETTER` | tasks, paginated, filterable by status |
| GET | `/jobs/{id}/metrics` | throughput, latency percentiles, 429s, retries, spend |
| POST | `/jobs/{id}/pause`, `/jobs/{id}/resume` | stop or restart taking new tasks |
| POST | `/jobs/{id}/budget` | raise the budget, e.g. `{"maxBudgetUsd": 10}`; a job paused for budget continues |
| GET, PUT | `/admin/concurrency` | rate control mode and its settings |
| GET, PUT | `/admin/retry`, `/admin/mock-provider` | retry policy and mock behaviour, used by the benchmarks |
| POST | `/admin/reset` | reset rate control and mock state |
| GET | `/health` | checks the database connection |

The admin settings apply to the instance that receives the request, not to the whole cluster.

## Benchmarks

I compared the rate control modes against the mock provider, set to accept 10 requests per second: 1,000 prompts per run, each scenario run three times. In the second test the provider's limit drops from 20 to 5 requests per second partway through the job.

| Strategy | Steady limit: time | 429s | Limit drops: time | 429s |
|---|---:|---:|---:|---:|
| Fixed limit (16 in the steady test, 4 in the other) | 110.3 s | 617 | 152.9 s | 32,482 |
| AIMD on requests in flight | 114.5 s | 24 | 172.9 s | 31 |
| AIMD on request rate (default) | 108.4 s | 21 | 151.1 s | 47 |

The fixed limit in the steady test used the provider-wide pause described in the architecture notes; without it, the same setting took 108.0 s and caused 44,786 rate-limit errors.

Rate control was the fastest in both tests. When the limit dropped, it finished 1.2% sooner than a fixed limit of 4, which is the right setting for the provider's starting limit, and received 47 rate-limit errors instead of 32,482. I chose its settings with a simulator of the system that I had first checked against earlier measurements, and the measured times came within 0.4% of its predictions. The benchmarks also exposed a bug in how rate control and the provider-wide pause worked together, which is now fixed and covered by a test.

[docs/experiments.md](docs/experiments.md) describes the method and every run, including the ones where my design lost.

To run them yourself (about an hour; `caffeinate` keeps a Mac awake, because sleep spoils the timings):

```bash
python3 -m venv .venv
source .venv/bin/activate
pip install -r benchmarks/requirements.txt
caffeinate -i python3 benchmarks/run_benchmark.py --only v3 --repeat 3
```

## Tests

```bash
mvn test
./scripts/smoke-test.sh
./scripts/demo-crash-recovery.sh
```

`mvn test` runs 150 unit and integration tests against a real PostgreSQL started by Testcontainers, so Docker must be running. To use an existing empty database instead, set `BATCHFORGE_TEST_DB_URL` (the tests delete all its data). The smoke test builds the Docker image and runs a small job end to end, including two prompts the mock always rejects. The crash demo kills the app with `kill -9` partway through a batch and checks that the batch still finishes. GitHub Actions runs the tests and the smoke test on every push.

The integration tests cover the parts that are easy to get wrong:

- eight threads racing for the same tasks: every task is taken once, the budget is never overspent and the per-job limit holds;
- a worker that comes back after its lease expired cannot overwrite the new result;
- a call whose outcome is unknown is not paid for twice;
- retries, permanent failures, the cache and the results export;
- two full copies of the app sharing one queue while one of them shuts down mid-job;
- the rate controllers' behaviour on 429s, slow responses and pauses.

## Running several instances

Every instance coordinates through PostgreSQL alone, so you can run as many as you like against one database. The chaos test starts three instances behind nginx, kills one with `kill -9` every 10 seconds while a 1,000-prompt job runs, restarts it, and then checks the database. Stop the single-instance setup first, since both use port 8080:

```bash
docker compose down
./scripts/chaos-multi-instance.sh
```

In the recorded run all 1,000 tasks finished, none was saved twice, and no budget reservation was left behind. Eleven tasks were taken over from killed instances.

## Configuration

All settings live under `batch-orchestrator` in `src/main/resources/application.yml`: worker threads, lease timings, retry backoff, rate control and its parameters, model prices and the mock provider's behaviour.

## Project layout

| Path | Contents |
|---|---|
| `src/main/java/com/batch-orchestrator` | the application |
| `src/main/resources/db/migration` | database schema (Flyway) |
| `src/test` | unit and integration tests |
| `scripts` | smoke test, crash demo, chaos test |
| `benchmarks` | benchmark runner and recorded results |
| `docs` | architecture notes, benchmark write-up, simulator |
| `samples` | example input files |

## Limitations

- Rate control runs separately in each instance. Several instances calling the same provider each find their own rate, so together they can exceed its limit until the 429s slow them all down.
- If a worker dies after the provider has answered but before the answer is saved, the prompt may be sent again. Its reserved cost is counted as spent, because Batch Orchestrator cannot know whether the first call was billed.
- A task that keeps getting 429s is retried indefinitely, because rate-limit errors don't use up attempts.

More in [docs/architecture.md](docs/architecture.md#limitations).
