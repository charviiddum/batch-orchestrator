# Experiments: fixed vs adaptive concurrency

## Question

When a provider enforces a request-rate limit, how should a batch orchestrator choose how many requests to keep
in flight? We compare a naive client, the standard fix (backoff + Retry-After), a limit hand-tuned for the known
provider limit, and the AIMD controller. Then we change the provider's limit mid-run.

## Setup

- One BatchForge instance (Docker Compose, PostgreSQL 16), 20 worker threads.
- Mock provider: 200 ± 100 ms latency, 5% transient 5xx, 2% timeouts (1.5 s), 429 with `Retry-After: 1s` above
  the rate limit (token bucket), seed 42. Failure injection is deterministic per (seed, task, attempt); the
  token bucket is wall-clock based, so results vary slightly between runs (use `--repeat`).
- Dataset: `samples/prompts.jsonl` (1,000 prompts unless `--tasks` is given). Result cache disabled so every
  run makes every provider call. `maxAttempts=10`; 429s do not consume attempts.
- At 10 req/s and ~0.2 s latency, the sustainable concurrency is about 10 × 0.2 = **2**.

| Scenario | Concurrency | Retry policy |
|---|---|---|
| Fixed 16, immediate retry | FIXED 16 | no delay, Retry-After ignored |
| Fixed 16, backoff + Retry-After | FIXED 16 | exponential backoff with jitter, Retry-After honoured |
| Fixed 2 (hand-tuned) | FIXED 2 | backoff + Retry-After |
| AIMD, floor rounding (v1) | ADAPTIVE from 5, `floor(limit × factor)` | backoff + Retry-After |
| AIMD, ceil rounding | ADAPTIVE from 5, `min(limit − 1, ceil(limit × factor))` | backoff + Retry-After |
| Step: Fixed 4 | FIXED 4 (right for 20 req/s) | backoff + Retry-After |
| Step: AIMD | ADAPTIVE from 5, ceil | backoff + Retry-After |
| `…_pause` variants (v2) | as above + `pauseOnRetryAfter` | a 429 pauses all dispatch for Retry-After |

In the step scenarios the provider starts at 20 req/s (sustainable concurrency ≈ 4) and drops to 5 req/s
(≈ 1) once 40% of the job is finished.

### Why compare floor and ceil?
A first demo run showed the controller cutting 3 → 1 on a 429 (`floor(3 × 0.5)`), a 67% cut that idles half
the available capacity. Ceil rounding cuts 3 → 2 and still guarantees a decrease of at least one slot.
The benchmark measures whether that change matters.

## How to run

```bash
docker compose down -v && docker compose up --build -d     # fresh database, no other jobs running
python3 -m venv .venv && source .venv/bin/activate
pip install -r benchmarks/requirements.txt
python3 benchmarks/run_benchmark.py --tasks 300                        # quick check (~5 min)
caffeinate -i python3 benchmarks/run_benchmark.py --repeat 3           # everything (~75 min)
caffeinate -i python3 benchmarks/run_benchmark.py --only v2 --repeat 3 # pause vs no pause (~55 min)
```

Each run writes `benchmarks/results/<timestamp>/` with `summary.md`, `runs.csv` (one row per run),
`timeseries.csv` (progress and in-flight limit sampled every 0.5 s), `events.json` (every controller decision),
`config.json` and three charts: `steady_comparison.png`, `steady_concurrency.png`, `step_change.png`.

## Metrics

- **Completion time**: measured by the benchmark client from submission until the job is terminal (the
  server's figure is recorded too; disagreement above 2 s is flagged as a clock problem).
- **Throughput**: succeeded tasks / completion time.
- **429s**: provider rate-limit responses. Each one is a request the provider had to reject; real providers can
  escalate repeated violations.
- **Retries / wasted attempts**: attempts beyond one per task.
- **p95 latency**: of successful provider calls only (excludes queueing and retry waits).

## Results: v1 (Retry-After honoured per task)

Run `benchmarks/results/20261211-143458`: 1,000 tasks × 3 repeats per scenario, MacBook Air, Docker Desktop.
Completion times are client-observed (see that folder's `NOTE.md`: the server-side figure for two runs included
time the machine spent asleep). Spend was **$0.2177 in all 21 runs**: every strategy paid for exactly the same
provider work, because failure injection is deterministic.

**Throughput ceiling.** The job needs about 1,073 rate-limited provider calls (1,000 tasks + 73 retries for
injected 5xx/timeouts), so at 10 req/s no strategy can finish much faster than ~107 s.

### Steady provider limit: 10 req/s

| Scenario | Completion (s) | Tasks/s | 429s per 1,000 tasks |
|---|---:|---:|---:|
| Fixed 16, immediate retry | 106.8 ± 0.0 | 9.36 | 74,574 ± 1,323 |
| Fixed 16, backoff + Retry-After | 109.0 ± 1.2 | 9.18 | 45,780 ± 115 |
| Fixed 2 (from rate × latency) | 126.0 ± 0.2 | 7.93 | 0 |
| AIMD, floor rounding (v1) | 128.8 ± 3.2 | 7.77 | 154 ± 131 |
| **AIMD, ceil rounding** | **108.8 ± 0.6** | **9.19** | **1,539 ± 108** |

![Steady comparison](../benchmarks/results/20261211-143458/steady_comparison.png)

1. **AIMD (ceil) runs within ~2% of the ceiling** and delivers 98% of the naive client's throughput while
   receiving **48× fewer 429s** (74,574 → 1,539). Against fixed 16 with backoff it is equally fast with
   **30× fewer 429s**.
2. **The "correct" fixed limit is not correct.** Concurrency 2 comes from rate × latency (10 × 0.2 s), but it
   ignores per-task database overhead and the 1.5 s timeouts that hold a slot. It never saw a 429, but sent only
   ~8.5 of the 10 requests per second the provider allowed. AIMD (ceil) finished **13.7% faster** without being told the limit.
3. **The rounding fix mattered.** Floor rounding repeatedly cut 3 → 1 (see `steady_concurrency.png`); ceil
   rounding finished **15.5% faster**, with much lower variance.
4. **The naive client only wins because the mock forgives it.** Immediate retry is fastest by 2 s, but it sent
   75 rejected requests per task. A real provider would escalate that (longer Retry-After, temporary bans).

![AIMD limit over time](../benchmarks/results/20261211-143458/steady_concurrency.png)

### Provider limit drops from 20 to 5 req/s after 40% of the job

| Scenario | Completion (s) | Tasks/s | 429s per 1,000 tasks |
|---|---:|---:|---:|
| Fixed 4 (tuned for 20 req/s) | 153.1 ± 1.1 | 6.53 | 32,995 ± 1,201 |
| AIMD, ceil rounding | 162.1 ± 2.4 | 6.17 | 2,081 ± 704 |

![Step change](../benchmarks/results/20261211-143458/step_change.png)

**AIMD did not win this one.** It sent 16× fewer rejected requests but finished 5.9% later, in all three
repeats. The timeline shows why:

- Before the drop AIMD is *ahead*: it probes up to 7 slots while fixed 4 stays at 4.
- After the drop the sustainable concurrency is about 5 × 0.2 ≈ 1.2 slots, which an integer limit cannot
  express. Limit 2 overshoots and is halved, so AIMD spends 85–89% of the time at 1 slot (mean in flight 1.1).
  One slot delivers ~4.2–4.5 tasks/s, slightly below the 5 req/s available, and a 1.5 s timeout stalls it
  completely. Fixed 4 (mean in flight 2.1) keeps the bucket drained, at the price of 33k rejections.

### Finding that shaped v2: Retry-After was only honoured per task

After a 429 the rejected task waited for Retry-After, but the slot it freed immediately claimed the *next*
task, which was rejected again at once. That explains why "fixed 16 with backoff" still received 45,780
rejections, and much of AIMD's count at a limit of 1–2. v2 adds a provider-wide pause
(`pause-on-retry-after`): a 429 with Retry-After stops all new dispatch until it expires.

## Results: v2 (provider-wide pause)

Run `benchmarks/results/20261211-154002`: 1,000 tasks × 3 repeats, under `caffeinate -i` (no clock warnings).
All eight scenarios ran in the same session, so the with/without-pause pairs are directly comparable. The
Pauses column of that run's `summary.md` is wrong (cumulative counter); see its `NOTE.md`.

### Steady provider limit: 10 req/s

| Scenario | Completion (s) | Tasks/s | 429s per 1,000 tasks |
|---|---:|---:|---:|
| Fixed 16, backoff + per-task Retry-After | 108.0 ± 0.7 | 9.26 | 44,786 ± 1,444 |
| Fixed 16, backoff + **provider pause** | 110.8 ± 0.6 | 9.03 | 617 ± 1 |
| AIMD, ceil | 109.8 ± 1.0 | 9.11 | 986 ± 80 |
| AIMD, ceil + **provider pause** | 115.1 ± 1.6 | 8.69 | 25 ± 1 |

### Provider limit drops from 20 to 5 req/s after 40% of the job

| Scenario | Completion (s) | Tasks/s | 429s per 1,000 tasks |
|---|---:|---:|---:|
| Fixed 4 | 153.2 ± 0.9 | 6.53 | 33,386 ± 310 |
| Fixed 4 + **provider pause** | 166.6 ± 0.4 | 6.00 | 128 ± 3 |
| AIMD, ceil | 162.0 ± 2.1 | 6.17 | 2,589 ± 219 |
| AIMD, ceil + **provider pause** | 175.0 ± 0.6 | 5.71 | 31 ± 1 |

Charts: `steady_comparison.png`, `steady_concurrency.png`, `step_change.png` in the run folder.

### What v2 shows

1. **The hypothesis holds.** Honouring Retry-After for the whole client removes the "slot hops to the next task
   and is rejected again" loop: 429s fall **73×** at fixed concurrency 16 (44,786 → 617), **39×** with AIMD
   (986 → 25) and **261×** for fixed 4 in the step test (33,386 → 128).
2. **It is not free.** Completion time rises 2.6% (fixed 16), 4.8% (AIMD) and 8.7% (fixed 4, step). Each 429
   stops all dispatch for the full 1 s Retry-After, while the mock's token bucket starts refilling after 100 ms.
   Against a real provider whose Retry-After reflects its actual recovery time, the cost should be smaller; that
   is an assumption, not something measured here.
3. **AIMD + pause is over-damped.** On a 429 it both halves the limit *and* pauses, so it reacts twice to the same
   signal. It has the fewest rejections of any strategy (25 per 1,000 tasks, against 44,786 for fixed 16 with
   per-task backoff: **1,791× fewer** for 6.6% more time) but is the slowest.
4. **The v1 conclusions reproduce.** Without the pause, AIMD again matched fixed 16 within 2% (109.8 vs 108.0 s)
   with 45× fewer 429s, and again lost the step test to fixed 4 by ~6% (162.0 vs 153.2 s).

### Decision

`pause-on-retry-after` was turned **on by default** (benchmark v3 later turned it off again for the rate mode;
see [v3 decision](#decision-1)). Repeated 429s are what a provider escalates (longer back-offs,
temporary blocks), and Retry-After is the provider's explicit instruction; a 3–9% slower batch is a reasonable
price for sending 39–261× fewer requests it has already said it will reject. It stays switchable for providers
known to send very conservative Retry-After values.

### Ideas not yet tested

- **Gentler decrease while pausing.** Since the pause already absorbs the burst, AIMD could cut by 0.75 instead
  of 0.5 when it pauses, removing the double reaction in point 3.
- **Rate-based control.** The step test needs ~1.2 requests in flight, which an integer concurrency limit cannot
  express. A client-side token bucket whose *rate* is AIMD-controlled would remove that quantisation.

## v3: AIMD on the request rate

### Why
v1 and v2 found one scenario the adaptive controller lost: after the provider's limit dropped to 5 req/s, it
needed ~1.2 requests in flight, which an integer limit cannot express. It spent 85–89% of the time at 1 slot
(too slow) and probed 2 (rejected). v3 controls a *rate* instead (`ADAPTIVE_RATE`, see
[architecture](architecture.md#adaptive_rate-aimd-on-the-request-rate-default)).

### Designed with a calibrated model, not by trial and error
Every benchmark run costs about an hour, so the parameters were chosen with a time-stepped model of the worker
pool, the database overhead and the mock provider (`docs/simulation/sim.py`). Before using it for design it was
checked against all ten measured v1/v2 scenarios:

| Scenario | Model (s) | Measured (s) | Error |
|---|---:|---:|---:|
| Fixed 16, immediate retry | 106.7 | 106.8 | −0.1% |
| Fixed 16, backoff | 107.6 | 108.0 | −0.4% |
| Fixed 2 | 129.1 | 126.0 | +2.4% |
| AIMD concurrency | 109.3 | 109.8 | −0.4% |
| Fixed 16 + pause | 111.0 | 110.8 | +0.2% |
| AIMD concurrency + pause | 116.8 | 115.1 | +1.4% |
| Step: fixed 4 | 155.8 | 153.2 | +1.7% |
| Step: AIMD concurrency | 163.3 | 162.0 | +0.8% |
| Step: fixed 4 + pause | 170.2 | 166.6 | +2.2% |
| Step: AIMD concurrency + pause | 174.8 | 175.0 | −0.1% |

Completion times match within ±2.4%. The model under-counts 429s when there is no provider pause (it is
optimistic about how fast a rejected slot returns), so its 429 numbers are only indicative.

A grid search over the rate controller (decrease factor, increase step, window, cooldown, burst, slow start,
measured decrease, pause) showed plain rate-AIMD still losing to fixed 4 by ~1% because it climbed from 5 to
20 req/s too slowly. Slow start plus a decrease to the measured accepted rate fixed both phases.
`python3 docs/simulation/compare_strategies.py` reproduces the comparison (5 seeds):

| Strategy (model) | Step (s) | Step 429s | Steady (s) | Steady 429s |
|---|---:|---:|---:|---:|
| Fixed 4 | 154.4 | 22,421 | 107.4 | 12,494 |
| AIMD concurrency + pause (v2 default) | 172.2 | 32 | 116.3 | 26 |
| **AIMD rate** | **151.5** | **50** | **108.8** | **25** |
| AIMD rate + pause | 155.9 | 23 | 110.0 | 16 |

**Prediction to verify:** AIMD on the rate beats fixed 4 in the step test by ~2% with several hundred times
fewer 429s, and stays within ~1% of the fastest steady-state strategies. The provider-wide pause costs it
1–3%.

### Results

Run `benchmarks/results/20261211-172903`: 1,000 tasks × 3 repeats under `caffeinate -i`, all eight scenarios in
one session (the v2 pause scenarios were re-run alongside as reference). Spend was $0.2177 in every run.

**Steady provider limit: 10 req/s**

| Scenario | Completion (s) | Tasks/s | 429s per 1,000 tasks | Model (s) |
|---|---:|---:|---:|---:|
| Fixed 16 + provider pause | 110.3 ± 0.3 | 9.07 | 617 | 111.0 |
| AIMD concurrency + pause (v2 default) | 114.5 ± 0.5 | 8.73 | 24 | 116.3 |
| **AIMD rate** | **108.4 ± 0.1** | **9.23** | **21** | 108.8 |
| AIMD rate + pause | 192.7 ± 0.2 | 5.19 | 13 | 110.0 |

**Provider limit drops from 20 to 5 req/s after 40% of the job**

| Scenario | Completion (s) | Tasks/s | 429s per 1,000 tasks | Model (s) |
|---|---:|---:|---:|---:|
| Fixed 4 | 152.9 ± 0.1 | 6.54 | 32,482 | 154.4 |
| AIMD concurrency + pause (v2 default) | 172.9 ± 3.3 | 5.78 | 31 | 172.2 |
| **AIMD rate** | **151.1 ± 0.5** | **6.62** | **47** | 151.5 |
| AIMD rate + pause | 154.6 ± 1.1 | 6.47 | 32 | 155.9 |

### What v3 shows

1. **The prediction held for AIMD on the rate.** It was the fastest strategy in both scenarios. In the step
   test it beat the hand-tuned fixed 4 by 1.2% while sending **~690× fewer** requests the provider rejected
   (47 vs 32,482), which closes the loss v1 and v2 recorded. In the steady test it was 1.7% faster than fixed 16
   with a pause and sent 29× fewer rejected requests. Both results are within 0.4% of the model.
2. **One result contradicted the model: rate control plus the provider pause took 192.7 s in the steady test**,
   78% slower than without the pause and 75% above the prediction. The step test showed no such loss
   (154.6 s, near the model's 155.9 s).
3. **Cause: a defect in the worker loop, not in the controller.** A thread took its rate token *before* waiting
   for the pause, then held it until the pause ended. During every pause each waiting thread collected a token,
   so when the pause lifted they all fired at once (16 held tokens plus the full bucket), hit the provider limit
   together, and triggered the next pause. The model had assumed the opposite order. Running the model with the
   loop's real order reproduces the slowdown's direction (110 → 136 s) but only about a third of its size, so
   something else in the real system amplifies it; the fix removes the mechanism the model does reproduce.
4. **Fix** (`WorkerPool`): a token taken while a pause is in force is given back and the thread waits for the
   pause before asking again, so at most the bucket (0.2 s of the rate) goes out when it lifts. Regression test
   `WorkerPoolGateTest.threadsDoNotHoardRateTokensDuringAPause` measures that burst: 25–26 requests before the
   fix, 10 after (limit 14). With the fix, the model puts rate + pause at 110.7 s steady and 158.1 s step.
5. **Re-measured after the fix** (run `benchmarks/results/20261211-185634`, 1,000 tasks × 3, only the two
   affected scenarios):

   | AIMD rate + pause | Before fix | After fix | Model, after fix | AIMD rate, no pause |
   |---|---:|---:|---:|---:|
   | Steady 10 req/s | 192.7 ± 0.2 s, 13 × 429 | **110.2 ± 0.3 s**, 16 × 429 | 110.7 s | 108.4 s, 21 × 429 |
   | Limit drops 20 → 5 req/s | 154.6 ± 1.1 s, 32 × 429 | 163.4 ± 7.8 s, 19 × 429 | 158.1 s | 151.1 s, 47 × 429 |

   The steady-state slowdown is gone: 192.7 → 110.2 s, within 0.5% of the model. In the step test the fix
   did not help: the runs were 160.8, 157.3 and 172.2 s, so the spread is wide and the mean is above the
   pre-fix run. Its cause is not yet diagnosed (the timeline chart of that run is the place to start). With
   or without the fix, the pause made rate mode slower in both scenarios.

### Decision

- `ADAPTIVE_RATE` stays the default mode, now with measurements behind it.
- `pause-on-retry-after` is now **off by default**. AIMD on the rate already slows itself to what the provider
  accepts; adding the pause made it slower in both scenarios, also after the fix (+1.7% steady, +8% in the step
  test), for 21 → 16 and 47 → 19 rejected requests per 1,000 tasks. The pause stays the
  recommendation for `FIXED` and `ADAPTIVE` mode, which have no rate to lower (v2: 39–261× fewer 429s).

## Multi-instance chaos test

`scripts/chaos-multi-instance.sh`: three instances behind nginx share one PostgreSQL; instances are killed with
`kill -9` at random while a 1,000-task job runs, then restarted.

| Check | Result |
|---|---|
| Tasks in a final state | 1,000 / 1,000 |
| Tasks committed twice | 0 |
| Results (one per succeeded task) | 1,000 |
| Budget reservation or concurrency slot leaked | none |
| Attempts left open | none |
| Tasks recovered after their lease expired | 11 (`LEASE_EXPIRED`) |
| Late writes rejected by fencing | 0 (`LEASE_LOST`) |
| Attempts per instance | 368 / 347 / 369 |

Every invariant held. No late write needed rejecting in this run because killed instances never came back
mid-call; `WorkerProcessingIntegrationTest` covers that case directly (a zombie worker's write is rejected).

## Real model

The mock limits requests per second and never slows down under load. A real model server is the opposite: it
has no explicit 429 limit, but its latency grows as requests queue. That exercises the controllers' latency
signal, which the mock never triggers.

```bash
ollama pull llama3.2:1b
OPENAI_ENABLED=true docker compose up --build -d
caffeinate -i python3 benchmarks/run_benchmark.py --real-model llama3.2:1b --repeat 2
```

Scenarios: fixed 1, 4 and 16 in flight, AIMD on concurrency (from 2) and AIMD on rate (from 1 req/s), with a
2 s mean-latency target (`--latency-threshold-ms`). 100 tasks, at most 64 output tokens each, after a warm-up
job so model loading does not count. Expected shape (written before the run): fixed 1 is slow, fixed 16 is
fast but with very high latency per request (requests wait in Ollama's queue), and the adaptive modes should
settle near the knee where throughput stops improving.

### Results

Run `benchmarks/results/20261211-195723`: `llama3.2:1b` on a MacBook Air (Apple M5) through Ollama 0.40, 100
tasks × 2 repeats, at most 64 output tokens. No 429s, retries or errors in any run. Spend is notional (the
default price applied to a free local model).

| Scenario | Completion (s) | Tasks/s | p95 latency (ms) |
|---|---:|---:|---:|
| Fixed 1 | 138.7 ± 0.3 | 0.72 | 1,547 ± 50 |
| Fixed 4 | 135.0 ± 1.8 | 0.74 | 5,674 ± 169 |
| Fixed 16 | 134.6 ± 1.0 | 0.74 | 22,199 ± 774 |
| **AIMD concurrency** (2 s latency target) | **136.1 ± 1.9** | **0.73** | **2,851 ± 70** |
| AIMD rate (2 s latency target) | 146.1 ± 4.6 | 0.68 | 5,665 ± 286 |

### What the real model shows

1. **This server handles one request at a time.** Throughput is flat at 0.72–0.74 tasks/s from 1 to 16 in
   flight, and p95 latency grows in proportion (1.5 → 5.7 → 22.2 s): extra requests only wait in Ollama's
   queue. Fixed 16 gained 3% over fixed 1 (overlapping the app's own overhead with generation) for 14× the
   latency. The prediction that fixed 1 would be slow was wrong; the knee is at 1–2 in flight.
2. **AIMD on concurrency found the knee.** It finished within 1.1% of the fastest run (fixed 16) with
   **7.8× lower p95 latency** (2.9 s against 22.2 s), from its latency signal alone, with no knowledge of the
   server.
3. **AIMD on the rate did worst** (8.5% slower than fixed 16, p95 5.7 s). A cap on requests in flight bounds a
   server's queue directly: with ~1.4 s per request, a 2 s target means about two in flight, whatever happens.
   A rate only bounds the queue while it is below the server's capacity (~0.72 req/s here): above it the queue
   grows, below it the server idles, and the controller has to find that exact value through a latency signal
   that lags by a whole window of requests. The timeline chart of the run (`real_timeline.png`) is the place to
   confirm this.

### Decision

No single controller wins both kinds of provider, and the benchmarks say which to use where:

- **Hosted APIs that limit requests per second** (429 + Retry-After): `ADAPTIVE_RATE`, the default (mock
  benchmarks v3: fastest strategy, 690× fewer 429s than a hand-tuned limit).
- **Self-hosted model servers** (Ollama, vLLM, TGI) whose limit is capacity, not a quota: `ADAPTIVE` with a
  latency target (`PUT /api/v1/admin/concurrency {"mode":"ADAPTIVE","latencyThresholdMs":2000}`).

Not tested: a server running several requests in parallel (`OLLAMA_NUM_PARALLEL` > 1), where the knee would
sit higher; larger models; longer outputs.

## Threats to validity

- Laptop sleep corrupts server-side timings (it happened twice in v1). Run under `caffeinate -i`.
- Single machine: the app, PostgreSQL and the benchmark client share CPU.
- The mock limits requests per second, not tokens per minute, and has no queueing: latency does not rise
  under load, so the controller's latency signal is never exercised here.
- The hand-tuned baseline is tuned with knowledge of the mock's settings, which a real client rarely has.
