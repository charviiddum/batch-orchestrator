# Architecture

This is a single Spring Boot application. You can run one copy or several against the same PostgreSQL
database; the copies never talk to each other, only to the database.

## The parts

```
REST API ──► JobService ─────────────────────────► PostgreSQL
                                                      ▲
WorkerPool (20 threads)                               │
  └─ each thread: wait for a free slot ─► wait for the rate limiter ─► Worker
                                                      │
       Worker: claim a task (short transaction) ──────┤
               call the model (no transaction open)   │
               save the result (short transaction) ───┘

Background jobs:
  WorkerHeartbeat      every 10 s   renews the leases of tasks this instance is working on
  TaskRecoveryService  every 5 s    puts tasks with expired leases back in the queue
  JobReconciler        every 2 s    pauses jobs that ran out of budget, marks finished jobs complete
```

No database transaction stays open while a model call is in progress. A call can take seconds; a transaction
held that long would block other workers and tie up database connections.

## Life of a task

| From | What happens | To |
|---|---|---|
| PENDING | a worker claims it | RUNNING |
| PENDING | an identical request is already in the cache | SUCCEEDED |
| RETRY_WAIT | its retry time has passed and a worker claims it | RUNNING |
| RUNNING | the provider answers | SUCCEEDED |
| RUNNING | HTTP 429 (the attempt is not counted) | RETRY_WAIT |
| RUNNING | server error or timeout, attempts left | RETRY_WAIT |
| RUNNING | server error or timeout, no attempts left | DEAD_LETTER |
| RUNNING | the provider rejects the request as invalid (400) | DEAD_LETTER |
| RUNNING | the lease expires, attempts left | RETRY_WAIT |
| RUNNING | the lease expires, no attempts left | DEAD_LETTER |

A job goes `QUEUED → RUNNING → COMPLETED`, or `COMPLETED_WITH_ERRORS` if any task ended in DEAD_LETTER. You can
pause and resume a running job through the API. A job that runs out of budget moves to `PAUSED_BUDGET` and
continues when you raise the budget.

## Claiming a task

The claim query looks like this, simplified:

```sql
SELECT t.* FROM tasks t JOIN jobs j ON j.id = t.job_id
WHERE t.status IN ('PENDING', 'RETRY_WAIT') AND <retry time has passed>
  AND j.status IN ('QUEUED', 'RUNNING') AND j.running_tasks < j.max_concurrency
ORDER BY t.created_at, t.line_no
LIMIT 1
FOR UPDATE OF t SKIP LOCKED
```

`FOR UPDATE` locks the chosen row, and `SKIP LOCKED` makes other workers pass over locked rows instead of waiting
for them. Twenty threads, or three instances of twenty threads each, can run this query at the same moment and
each gets a different task.

In the same transaction the worker checks the result cache, reserves budget and takes the lease. If any step
fails, for example because another worker has just used the last of the budget, the transaction rolls back and
the task is left as it was.

## Leases and late workers

A claimed task records which worker owns it, when its lease expires (30 seconds later) and a lease version that
goes up by one on every claim. The worker renews the lease every 10 seconds while the model call runs. If the
worker crashes, the lease expires and the recovery job returns the task to the queue.

Every write a worker makes about a task (renewing the lease, saving a result, recording a failure) includes the
condition `status = 'RUNNING' AND lease_owner = ? AND lease_version = ?`. Imagine worker A stalls for a minute,
its lease expires, and worker B claims the task. When A wakes up and tries to save its result, the version no
longer matches, so the write changes nothing. This technique is usually called a fencing token.

An earlier design used the attempt counter as the version. That doesn't work here: a 429 gives the attempt
back, so the same number can come round again. The separate `lease_version` only ever increases.

## Budget

When a worker reserves budget for a task, this condition must hold:

```
spent so far + reserved by tasks in flight + this task's worst-case cost ≤ budget
```

It is checked and applied in one statement, `UPDATE jobs SET reserved_cost_usd = reserved_cost_usd + ? WHERE
... AND actual_spend_usd + reserved_cost_usd + ? <= max_budget_usd`. PostgreSQL locks the job row for that
update, so two workers cannot both squeeze in under the limit.

The worst-case cost is the estimated prompt tokens times 1.25, plus 8, plus the full `maxOutputTokens`, at the
model's price. When the task finishes, its reservation is released and the real cost is recorded:

| Outcome | Recorded as spent |
|---|---|
| success | the actual cost from the token counts the provider returned |
| 429, server error, invalid request | nothing, because the provider presumably didn't bill it |
| timeout | the full reservation, because the request may have run and been billed |
| lease expired | the full reservation, for the same reason |

Exactly one of these paths releases a given reservation. Each one locks the task row first and only proceeds if
the task is still RUNNING under the same lease, so a success and an expired lease cannot both release it.

The token estimate is only an estimate. With a real provider, unusual text can produce more tokens than
expected. The real cost is still recorded, and the overrun is limited to the requests in flight at the time.

## When the outcome is unknown

Suppose the provider answers, but the worker dies before saving the answer. BatchForge can't tell whether the
call succeeded, so it records the reserved cost as spent and retries the task, and the provider may process the
same prompt twice. Nothing in this design can prevent that entirely, but it narrows the window: a worker that
lost its lease still writes the answer it received to the result cache, and the retry then finds it there
instead of calling the provider again.

## The cache and duplicate prompts

Each request gets a key: the SHA-256 hash of the model, the final prompt text, `maxOutputTokens`, `temperature`
and a cache version number. The key uses the prompt after the template is applied, not the raw input line, so
two lines that differ only in their `id` still match.

If the same request appears several times in one upload, BatchForge creates one task for it and records the
other lines in `task_aliases`. The export still returns a line for every input line, with `duplicateOfLine`
on the copies. Before this table existed, the export quietly skipped the copies; the CI smoke test caught that.

A request that matches a result from an earlier job is answered from the cache at no cost. Set
`cacheEnabled=false` on a job to bypass the cache, as the benchmarks do.

## How many requests are in flight

There are two separate limits.

**Per job.** `jobs.running_tasks` counts the job's tasks in flight. It is increased in the same statement that
reserves budget, with the condition `running_tasks < max_concurrency`, and decreased when the reservation is
released. The first version counted running tasks in the claim query instead. Several workers could read the
same count at once, and I saw a job with a limit of 8 running 10 tasks; the counter fixed that.

**Per instance.** The pool has 20 threads, but a thread may only call the provider after passing a gate, and
in rate mode also a rate limiter. Threads pass the gate before claiming a task, so a task's lease never runs
down while its thread waits for a slot. The gate and the rate limiter are set by one of three modes, which you
can switch at runtime with `PUT /api/v1/admin/concurrency`.

### FIXED

The gate allows a set number of requests at once and nothing changes it.

### ADAPTIVE: AIMD on requests in flight

The gate's limit moves with what the provider reports:

| Signal | Change |
|---|---|
| a 429 | halve the limit, then ignore further 429s for 2 s |
| 20 successes with mean latency above 2 s | multiply the limit by 0.75 |
| 20 successes with mean latency below that | add 1, up to the maximum |
| server error, timeout, invalid request | no change |

The 2-second pause after a decrease matters. When the limit is halved, requests that were already in flight
keep coming back with 429s; reacting to each of them would drive the limit down to the minimum.

Decreases round up but always remove at least one: a limit of 3 halves to 2. The first version rounded down,
so 3 became 1, which left half the available capacity idle. Rounding up finished the benchmark 15.5% faster.

This mode is the better choice for a self-hosted model, where the real limit is how many requests the server
can work on at once.

### ADAPTIVE_RATE: AIMD on the request rate (the default)

The first two benchmark rounds showed a weakness in counting requests in flight. When the provider's limit
fell to 5 requests per second, the right number in flight was about 1.2. A whole-number limit can only choose
1, which was too slow, or 2, which got rejected, and it lost to a fixed limit by about 6%.

In rate mode the gate stays open and a token bucket (`ClientRateLimiter`) paces the calls at a rate that can be
any number, such as 4.7 per second:

| Signal | Change |
|---|---|
| 10 successes with acceptable latency | double the rate until the first 429 or slow window, then add 0.5 per second |
| 10 successes with mean latency above the target | multiply the rate by 0.75 |
| a 429 | set the rate to the smaller of 0.75 × the current rate and 0.95 × the requests the provider accepted in the last second |

Each decrease is followed by 1 s during which no further decrease happens. The second rule for 429s does most of
the work when a limit collapses: if the provider drops from 20 to 5 requests per second, it accepts about 5 in
the next second, so one 429 brings the rate close to 5 instead of after several halvings. Doubling at the start
lets the client reach a fast provider's limit quickly.

The bucket holds at most 0.2 seconds' worth of tokens, so a client that has been idle cannot fire off a large
burst. A thread that takes a token but then finds no task, or finds its answer in the cache, gives the token
back.

I chose these numbers with a simulator of the worker pool and the mock provider (`docs/simulation/sim.py`),
after checking that it reproduced the measured times of ten earlier benchmark scenarios within 2.4%. The
benchmark afterwards confirmed its predictions to within 0.4%. [experiments.md](experiments.md) has the
numbers.

### Pausing everything on Retry-After

A 429 usually comes with a `Retry-After` header saying how long to wait. By default only the rejected task
waits that long. Its thread then picks up the next task and sends it straight away, and that request is often
rejected too. With `pause-on-retry-after: true`, a 429 stops all new requests from the instance until the
Retry-After time has passed. A later 429 can make the pause longer but never shorter.

The pause cut rate-limit errors by 39 to 261 times in the fixed and ADAPTIVE modes, for 3 to 9% more time.
It is off by default because the default rate mode already slows down on its own and was faster without it.

While a pause is on, threads do not hold rate tokens. A thread that gets a token during a pause returns it and
waits. An earlier version let every waiting thread keep its token, so they all fired together when the pause
ended, which caused the next round of 429s. That bug made one benchmark 78% slower; a regression test in
`WorkerPoolGateTest` now checks for it.

## Several instances

Each instance runs everything: the API, the worker pool and the three background jobs. They share work only
through the database. `SKIP LOCKED` gives each task to one worker, the budget and the per-job count are updated
in single statements on the job row, and the lease version stops a late worker from overwriting a newer result.

`docker-compose.cluster.yml` runs three instances behind nginx, and `scripts/chaos-multi-instance.sh` kills
them at random during a job and then checks the database. `MultiInstanceIntegrationTest` runs two instances in
CI.

## Why only PostgreSQL

The slow part of the system is the model provider, at around 10 requests per second in the benchmarks.
PostgreSQL with `SKIP LOCKED` can hand out thousands of tasks per second, so a message broker would add nothing
to throughput. Keeping everything in one database also means that claiming a task, checking the cache and
reserving budget are one transaction. With a separate queue, a crash between writing to the queue and writing
to the database could leave the two disagreeing.

A broker would make sense if other systems needed to consume task events, or if the claim rate were far
higher. Redis would make sense for a rate limit shared by all instances, which leads to the first limitation
below.

## Limitations

- Rate control, the rate limiter and the admin settings are per instance. Each instance looks for the
  provider's limit on its own, so N instances can together send up to N times the limit until the 429s slow
  them down. A limiter shared through Redis, or through a row in PostgreSQL, would fix this.
- The mock's failures are reproducible from its seed, but its rate limit depends on the clock, so repeated
  runs differ slightly.
- A task that keeps receiving 429s is never marked as failed, because 429s don't use up attempts.
- A worker that crashes before it has called the provider is still charged the reservation, because the
  recovery job cannot tell the difference.
