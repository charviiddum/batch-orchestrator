# BatchForge architecture

## Components (one Spring Boot process, any number of instances)

```
REST API (JobController) ──► JobService ──► PostgreSQL  ◄── source of truth
                                               ▲   ▲
WorkerPool (N threads) ─► ConcurrencyGate ─► Worker
                                               │   └─ TaskClaimService      (claim + cache + reserve, 1 short tx)
                                               │   └─ ProviderRouter ─► MockLlmProvider | OpenAiCompatibleProvider
                                               │   └─ TaskCompletionService (fenced commit, 1 short tx)
WorkerHeartbeat (every 10s)  ── renews leases of in-flight tasks
TaskRecoveryService (every 5s) ── requeues tasks whose lease expired
JobReconciler (every 2s)     ── budget pause + job completion safety net
```

No database transaction is ever open while a provider call is in flight.

## Task state machine

| From        | Event                                     | To           |
|-------------|-------------------------------------------|--------------|
| PENDING     | claimed                                   | RUNNING      |
| PENDING     | identical request found in result cache   | SUCCEEDED    |
| RETRY_WAIT  | `next_attempt_at` passed, claimed         | RUNNING      |
| RUNNING     | provider success                          | SUCCEEDED    |
| RUNNING     | 429 (attempt refunded)                    | RETRY_WAIT   |
| RUNNING     | 5xx / timeout, attempts left              | RETRY_WAIT   |
| RUNNING     | 5xx / timeout, attempts exhausted         | DEAD_LETTER  |
| RUNNING     | 400 / invalid prompt                      | DEAD_LETTER  |
| RUNNING     | lease expired (reaper), attempts left     | RETRY_WAIT   |
| RUNNING     | lease expired (reaper), attempts exhausted| DEAD_LETTER  |

RETRY_WAIT tasks are claimable directly once due: no separate "promoter" job.

Job: `QUEUED → RUNNING → COMPLETED | COMPLETED_WITH_ERRORS`, `RUNNING ⇄ PAUSED` (API),
`RUNNING → PAUSED_BUDGET → RUNNING` (after `POST /jobs/{id}/budget`).

## Key mechanisms

### Claiming (`TaskRepository.lockNextEligible`)
`SELECT … FROM tasks t JOIN jobs j … FOR UPDATE OF t SKIP LOCKED LIMIT 1` picks the oldest task that is
PENDING (or due RETRY_WAIT), whose job is QUEUED/RUNNING, whose job can afford the task's worst-case cost,
and whose job is below its own `max_concurrency`. In the same transaction the worker checks the cache,
reserves budget and takes the lease. If the reservation loses a race, the transaction rolls back and the task
is untouched.

### Leases and fencing
Every claim increments `tasks.lease_version`. `(lease_owner, lease_version)` is the fencing token: heartbeat,
success and failure writes all require `status='RUNNING' AND lease_owner=? AND lease_version=?`. A worker
whose lease expired and was reclaimed can therefore never overwrite the new owner's result.

*Deviation from the review notes:* the review proposed `attempt_count` as the fencing token. Because rate-limited
attempts refund `attempt_count`, the same value can recur, so a separate monotonic `lease_version` is used.

### Budget
Invariant at reservation time: `actual_spend + reserved + estimate ≤ max_budget`, enforced by a single
conditional `UPDATE jobs … WHERE actual_spend_usd + reserved_cost_usd + ? <= max_budget_usd`.
The per-task reservation lives in `tasks.reserved_cost_usd`. Exactly one path releases it (success,
failure or reaper), because each first locks the task row and requires `status='RUNNING'`.

| Outcome          | Reservation released | Charged as spend                           |
|------------------|----------------------|--------------------------------------------|
| success          | yes                  | actual cost from token usage               |
| 429 / 5xx / 400  | yes                  | 0 (assumed not billed)                     |
| timeout          | yes                  | full reservation (may have been billed)    |
| lease expired    | yes                  | full reservation (outcome unknown)         |

The estimate is a worst case (input-token heuristic × 1.25 + 8, plus the full `max_output_tokens`), so for the
mock provider actual ≤ reserved. Real providers can exceed the heuristic for unusual text; the overshoot is
recorded truthfully and bounded by one request per in-flight slot.

### Ambiguous outcomes (no exactly-once)
If the provider succeeded but the worker died or stalled before committing, the reaper charges the reservation
and requeues the task: the provider may run the request twice. BatchForge narrows this window instead of
pretending to close it. A late worker that lost its lease still writes its (valid, paid-for) response to
`result_cache`, so the retry is served from the cache without a second provider call.

### Idempotency and cache
`idempotency_key = SHA-256({v: cacheVersion, model, renderedPrompt, maxOutputTokens, temperature})`.
The rendered prompt is hashed rather than the raw JSONL line, so record ids and unused fields do not defeat
the cache. Duplicates inside one upload are collapsed; identical requests in later jobs are cache hits
(`task_results.from_cache = true`, no spend). Caching can be disabled per job (`cacheEnabled=false`) for
benchmarks.

### Concurrency control (two levels)

**Per job, strict.** `jobs.running_tasks` is incremented in the same conditional `UPDATE` that reserves budget
(`… AND running_tasks < max_concurrency`) and decremented in the same `UPDATE` that settles it. The check and
the increment are one statement under the job row lock, so the limit holds across threads and instances.
V1 used a `COUNT(*)` pre-check in the claim query; concurrent claimers all saw the same count and a job with
`maxConcurrency=8` was observed with 10 running tasks. That check is now only a pre-filter.

**Per instance, adaptive.** A fixed thread pool (`pool-size`, the maximum) plus a resizable `ConcurrencyGate`.
Threads pass the gate *before* claiming, so a claimed task never waits for a permit while its lease is running.
`AdaptiveConcurrencyController` (AIMD) moves the gate's limit:

| Signal | Action |
|---|---|
| HTTP 429 | `limit × 0.5`, rounded, then a 2 s cooldown during which further 429s are ignored |
| window of 20 successes, mean latency > 2000 ms | `limit × 0.75`, rounded (respects the cooldown) |
| window of 20 successes, mean latency OK | `limit = min(max, limit + 1)` |
| 5xx / timeout / 400 | neutral |

Rounding is configurable (`decrease-rounding`): `CEIL` (default) is `min(limit − 1, ceil(limit × factor))`,
so 3 → 2 on a 429; `FLOOR` (the first version) gives 3 → 1, which over-reacts at small limits. Results never
go below `min`.

The cooldown matters: when the limit is halved, requests already in flight still return 429s. Reacting to each
of them would collapse the limit to the minimum. Any decrease also discards the partial success window.
`FIXED` mode ignores all signals; switch at runtime with `PUT /api/v1/admin/concurrency`.

With `pause-on-retry-after: true` (the default since benchmark v2), a 429 carrying Retry-After pauses the whole gate (no new dispatch, in either
mode) until it expires; the pause can be extended but never shortened. Without it, Retry-After delays only the
rejected task and the freed slot immediately sends another request (benchmark v1 measured 45,780 rejections per
1,000 tasks at fixed concurrency 16 for that reason).

AIMD limits *concurrency*, not requests/tokens per minute. Under an RPM limit the sustainable concurrency is
about `rps × latency`; AIMD finds it by probing, which costs some 429s. A client-side token bucket would be the
direct tool when the provider's limit is known.

## Known limitations
- The AIMD controller and the admin API are per instance; N instances each probe the provider independently.
- The mock's rate limiter is time-based and therefore not deterministic (failure injection is).
- Infinite 429s never dead-letter a task, because rate-limited attempts are refunded.
- A worker that crashes before calling the provider is still charged its reservation (conservative).
