# Benchmarks

These are my notes from benchmarking Batch Orchestrator's rate control. The question throughout is simple: when a
provider limits how many requests it accepts, how should a batch client decide how fast to send them? Sending
too slowly wastes time. Sending too fast gets requests rejected with HTTP 429, and real providers respond to
repeated 429s with longer waits or temporary blocks.

I ran three rounds against a mock provider, then one against a real model, plus a chaos test of three
instances. Each round changed the design, so the notes are in the order things happened. All numbers are from
a MacBook Air.

## Setup

- One Batch Orchestrator instance with 20 worker threads, and PostgreSQL 16, both in Docker Compose.
- The mock provider answers in 200 ± 100 ms. It fails 5% of requests with a server error, lets 2% time out after
  1.5 s, and answers with a 429 and `Retry-After: 1` when requests exceed its rate limit. Its failures are
  reproducible from a fixed seed (42); its rate limit depends on the clock, so runs differ slightly and every
  scenario is repeated.
- 1,000 prompts from `samples/prompts.jsonl` per run, with the cache turned off so every run makes every call.
  Tasks get up to 10 attempts; 429s don't count as attempts.
- At 10 requests per second and about 0.2 s per request, the provider can handle about 10 × 0.2 = 2 requests
  in flight on average.

Two kinds of test:

- **Steady**: the limit stays at 10 requests per second.
- **Step**: the limit starts at 20 per second and drops to 5 once 40% of the job is done. This is the case a
  fixed setting cannot be right for both before and after.

What I measured:

- **Completion time**, from submitting the job until it finished, measured by the benchmark client. The server
  records its own figure; when the two differ by more than 2 s, the runner flags the run, because it usually
  means the laptop went to sleep.
- **429s per 1,000 tasks**: requests the provider had to reject.
- **p95 latency**: 95% of successful calls finished within this time. It doesn't include time spent waiting
  for a retry.

Spend was $0.2177 in every mock run. The mock's failures don't depend on the strategy, so every strategy paid
for exactly the same calls and only the timing differed.

### Running the benchmarks

```bash
docker compose down -v
docker compose up --build -d
python3 -m venv .venv
source .venv/bin/activate
pip install -r benchmarks/requirements.txt
caffeinate -i python3 benchmarks/run_benchmark.py --only v3 --repeat 3
```

`--only v1`, `v2` or `v3` selects a round; `--tasks 300` gives a quick check in a few minutes. Each run writes a
folder under `benchmarks/results/` with a summary, one CSV row per run, a progress time series sampled every
0.5 s, every decision the controller made, and charts. `--plot-only <folder>` redraws the charts.

## Round 1: fixed limits against AIMD on requests in flight

Run `benchmarks/results/20261211-143458`, three repeats per scenario. In this round a 429's Retry-After delayed
only the task that was rejected.

The job needs about 1,073 calls (1,000 prompts plus 73 retries after injected failures), so at 10 requests per
second nothing can finish much faster than 107 s.

Steady limit of 10 per second:

| Scenario | Time (s) | Tasks/s | 429s |
|---|---:|---:|---:|
| Fixed 16, retry immediately | 106.8 ± 0.0 | 9.36 | 74,574 |
| Fixed 16, backoff and Retry-After | 109.0 ± 1.2 | 9.18 | 45,780 |
| Fixed 2, from rate × latency | 126.0 ± 0.2 | 7.93 | 0 |
| AIMD, rounding down | 128.8 ± 3.2 | 7.77 | 154 |
| AIMD, rounding up | 108.8 ± 0.6 | 9.19 | 1,539 |

![Steady comparison](../benchmarks/results/20261211-143458/steady_comparison.png)

AIMD with rounding up came within 2% of the 107 s floor. It matched fixed 16 with backoff for speed and got 30
times fewer 429s.

The fixed limit of 2, worked out from the provider's published rate, was 16% slower than AIMD. It never
triggered a 429, but it only used about 8.5 of the 10 requests per second available, because the calculation
leaves out the time each task spends in the database and the 1.5 s timeouts that hold a slot.

Rounding mattered. Rounding down turned a limit of 3 into 1 on every 429 (you can see it in
`steady_concurrency.png`), and rounding up finished 15.5% faster with much less variation.

Retrying immediately was fastest by 2 s, but only because the mock doesn't punish it: it sent 75 rejected
requests per task.

Step from 20 to 5 per second:

| Scenario | Time (s) | Tasks/s | 429s |
|---|---:|---:|---:|
| Fixed 4, right for 20 per second | 153.1 ± 1.1 | 6.53 | 32,995 |
| AIMD, rounding up | 162.1 ± 2.4 | 6.17 | 2,081 |

![Step change](../benchmarks/results/20261211-143458/step_change.png)

Here AIMD lost: 16 times fewer 429s, but 5.9% slower, in all three repeats. Before the drop it was ahead, having
climbed to 7 requests in flight where the fixed setting stayed at 4. After the drop the right number in flight
was about 5 × 0.24 s = 1.2. A whole-number limit can't express that. A limit of 2 kept getting rejected and
halved, so AIMD spent 85 to 89% of the time at 1, which was slightly too slow, and a single 1.5 s timeout
stalled it completely.

Two runs in this round first looked much slower (247 s and 190 s). The laptop had gone to sleep and the
server's clock kept counting. The figures above use the client's timings; the run folder's `NOTE.md` explains,
and since then the runner measures on the client.

The round also showed something I hadn't expected. After a 429, the rejected task waited for Retry-After, but
its thread immediately took the next task, which was rejected too. That is why fixed 16 with backoff still
received 45,780 429s.

## Round 2: pausing everything on Retry-After

Run `benchmarks/results/20261211-154002`, three repeats, all scenarios in one session so the pairs with and
without the pause are directly comparable. The Pauses column in that run's summary is wrong because of a counter
that was never reset; the folder's `NOTE.md` explains and gives the correct values.

I added an option that stops all new requests from the instance until a 429's Retry-After has passed.

| Steady, 10 per second | Time (s) | 429s |
|---|---:|---:|
| Fixed 16, backoff | 108.0 ± 0.7 | 44,786 |
| Fixed 16, backoff, with pause | 110.8 ± 0.6 | 617 |
| AIMD | 109.8 ± 1.0 | 986 |
| AIMD with pause | 115.1 ± 1.6 | 25 |

| Step, 20 → 5 per second | Time (s) | 429s |
|---|---:|---:|
| Fixed 4 | 153.2 ± 0.9 | 33,386 |
| Fixed 4 with pause | 166.6 ± 0.4 | 128 |
| AIMD | 162.0 ± 2.1 | 2,589 |
| AIMD with pause | 175.0 ± 0.6 | 31 |

The pause did what I expected: 73 times fewer 429s for fixed 16, 39 times fewer for AIMD and 261 times fewer for
fixed 4 in the step test.

It also cost time: 2.6%, 4.8% and 8.7% respectively. Every 429 stops everything for the full second of
Retry-After, while the mock's bucket starts refilling after a tenth of a second. A real provider's Retry-After
probably reflects its recovery time better, but I haven't measured that.

AIMD with the pause reacts twice to the same 429: it halves its limit and it pauses. It had the fewest 429s of
anything I tested but was also the slowest.

The round 1 results held up: without the pause, AIMD again matched fixed 16 within 2% and again lost the step
test to fixed 4 by about 6%.

I turned the pause on by default after this round. Repeated 429s are what providers escalate, and a batch a few
percent slower seemed a fair price for sending 39 to 261 times fewer requests the provider had already said it
would reject. Round 3 changed that decision for the new default mode.

## Round 3: AIMD on the request rate

Rounds 1 and 2 left one loss to explain: the step test needs about 1.2 requests in flight, and a whole-number
limit can't do that. So I added a mode that controls the request rate instead, which can be any number
(described in [architecture.md](architecture.md#adaptive_rate-aimd-on-the-request-rate-the-default)).

### Choosing the settings with a simulator

A full benchmark round takes about an hour, which is too slow for trying out settings. I wrote a simulator of
the worker pool, the database overhead and the mock provider (`docs/simulation/sim.py`) and first checked it
against the ten scenarios I had already measured:

| Scenario | Simulated (s) | Measured (s) | Difference |
|---|---:|---:|---:|
| Fixed 16, retry immediately | 106.7 | 106.8 | −0.1% |
| Fixed 16, backoff | 107.6 | 108.0 | −0.4% |
| Fixed 2 | 129.1 | 126.0 | +2.4% |
| AIMD | 109.3 | 109.8 | −0.4% |
| Fixed 16 with pause | 111.0 | 110.8 | +0.2% |
| AIMD with pause | 116.8 | 115.1 | +1.4% |
| Step: fixed 4 | 155.8 | 153.2 | +1.7% |
| Step: AIMD | 163.3 | 162.0 | +0.8% |
| Step: fixed 4 with pause | 170.2 | 166.6 | +2.2% |
| Step: AIMD with pause | 174.8 | 175.0 | −0.1% |

All within 2.4%. The simulator undercounts 429s when there is no pause, so I only trusted its times.

I then searched over the rate controller's settings in the simulator. Plain AIMD on the rate still lost to
fixed 4 by about 1%, because climbing from 5 to 20 requests per second took too long. Two changes fixed it:
doubling the rate at the start, and cutting the rate on a 429 to what the provider had actually accepted in
the last second. `python3 docs/simulation/compare_strategies.py` reproduces the comparison. Averaged over five
seeds, the simulator predicted:

| Strategy | Step (s) | Step 429s | Steady (s) | Steady 429s |
|---|---:|---:|---:|---:|
| Fixed 4 | 154.4 | 22,421 | 107.4 | 12,494 |
| AIMD on requests in flight, with pause | 172.2 | 32 | 116.3 | 26 |
| AIMD on the rate | 151.5 | 50 | 108.8 | 25 |
| AIMD on the rate, with pause | 155.9 | 23 | 110.0 | 16 |

So the prediction was that rate control would beat fixed 4 in the step test by about 2% with a few hundred
times fewer 429s, and that the pause would cost it 1 to 3%.

### Results

Run `benchmarks/results/20261211-172903`, three repeats, all scenarios in one session.

| Steady, 10 per second | Time (s) | 429s | Simulated (s) |
|---|---:|---:|---:|
| Fixed 16 with pause | 110.3 ± 0.3 | 617 | 111.0 |
| AIMD on requests in flight, with pause | 114.5 ± 0.5 | 24 | 116.3 |
| AIMD on the rate | 108.4 ± 0.1 | 21 | 108.8 |
| AIMD on the rate, with pause | 192.7 ± 0.2 | 13 | 110.0 |

| Step, 20 → 5 per second | Time (s) | 429s | Simulated (s) |
|---|---:|---:|---:|
| Fixed 4 | 152.9 ± 0.1 | 32,482 | 154.4 |
| AIMD on requests in flight, with pause | 172.9 ± 3.3 | 31 | 172.2 |
| AIMD on the rate | 151.1 ± 0.5 | 47 | 151.5 |
| AIMD on the rate, with pause | 154.6 ± 1.1 | 32 | 155.9 |

Rate control was the fastest strategy in both tests. In the step test it beat fixed 4 by 1.2% and got 47
rejections instead of 32,482, about 690 times fewer. In the steady test it was 1.7% faster than fixed 16 with
the pause, with 29 times fewer rejections. Both times were within 0.4% of the simulator's prediction.

One result was far off: rate control with the pause took 192.7 s in the steady test, 78% slower than without
the pause and 75% slower than predicted.

### The bug behind the 192.7 s

The cause was the order of two steps in the worker loop. A thread took a rate token first and only then
checked for a pause. During a pause every waiting thread therefore held a token, and when the pause ended all of
them, 16 tokens plus a full bucket, went out at once. That burst exceeded the provider's limit and started the
next pause. The simulator had the steps in the opposite order. With the real order it reproduces the slowdown's
direction (110 → 136 s) but only about a third of its size, so something else in the real system made it
worse; I haven't found what.

The fix: a thread that gets a token while a pause is on gives it back and waits for the pause to end before
asking again, so the end of a pause releases at most the bucket's 0.2 seconds' worth. The test
`WorkerPoolGateTest.threadsDoNotHoardRateTokensDuringAPause` measures that burst: 25 to 26 requests before the
fix, 10 after.

I re-ran the two affected scenarios (run `benchmarks/results/20261211-185634`, three repeats):

| AIMD on the rate, with pause | Before the fix | After the fix | Simulated | Without the pause |
|---|---:|---:|---:|---:|
| Steady | 192.7 s, 13 × 429 | 110.2 ± 0.3 s, 16 × 429 | 110.7 s | 108.4 s, 21 × 429 |
| Step | 154.6 s, 32 × 429 | 163.4 ± 7.8 s, 19 × 429 | 158.1 s | 151.1 s, 47 × 429 |

The steady slowdown is gone. The step test didn't improve: the three runs took 160.8, 157.3 and 172.2 s, a
wide spread, and I haven't worked out why. The timeline chart in that run's folder is where I'd start.

### What I changed after round 3

Rate control is the default mode. The pause is now off by default: even after the fix it made rate control
1.7% slower in the steady test and 8% slower in the step test, and rate control already keeps 429s low without
it (21 and 47 per 1,000 tasks). For the fixed and in-flight modes, which have no rate to lower, I still
recommend turning the pause on.

## Real model

The mock limits requests per second and answers just as fast however busy it is. A real model server on a
laptop is the opposite: it never sends a 429, but requests wait in its queue and take longer as load grows. That
tests the controllers' latency rule, which the mock never triggers.

```bash
brew services start ollama
ollama pull llama3.2:1b
OPENAI_ENABLED=true docker compose up --build -d
caffeinate -i python3 benchmarks/run_benchmark.py --real-model llama3.2:1b --repeat 2
```

The runner first sends a small warm-up job so that loading the model doesn't count, then runs fixed 1, 4 and 16
in flight and both AIMD modes with a 2-second latency target. Each run is 100 prompts with at most 64 output
tokens.

Before the run I expected fixed 1 to be slow, fixed 16 to be fast with very long waits, and the adaptive modes
to settle where adding more requests stops helping.

Run `benchmarks/results/20261211-195723`, Llama 3.2 1B on Ollama 0.40, Apple M5, two repeats. No run had a
429, a retry or an error. The spend figures are notional, because a local model gets the default price.

| Scenario | Time (s) | Tasks/s | p95 latency (s) |
|---|---:|---:|---:|
| Fixed 1 | 138.7 ± 0.3 | 0.72 | 1.5 |
| Fixed 4 | 135.0 ± 1.8 | 0.74 | 5.7 |
| Fixed 16 | 134.6 ± 1.0 | 0.74 | 22.2 |
| AIMD on requests in flight | 136.1 ± 1.9 | 0.73 | 2.9 |
| AIMD on the rate | 146.1 ± 4.6 | 0.68 | 5.7 |

My expectation was wrong. This Ollama setup works on one request at a time: throughput stayed between 0.72
and 0.74 per second whether 1 or 16 requests were in flight, and latency grew in step with the queue. Fixed 16
was only 3% faster than fixed 1, probably because BatchForge's own database work overlapped with generation,
and its p95 latency was 14 times higher.

AIMD on requests in flight finished within 1.1% of fixed 16, with a p95 latency of 2.9 s instead of 22.2 s,
without being told anything about the server.

AIMD on the rate did worst, 8.5% slower than fixed 16. My explanation, which I haven't yet checked against the
run's timeline chart: limiting requests in flight caps the server's queue directly. At about 1.4 s per request,
a 2-second target means roughly two in flight. A rate only keeps the queue short if it is set just under what
the server can handle, about 0.72 per second here. Any higher and the queue grows; any lower and the server
sits idle. The controller has to find that exact value from a latency signal that arrives a full window of
requests late.

So neither mode wins everywhere. For hosted APIs that limit requests per second, use rate control, the
default. For self-hosted model servers, whose limit is how much work they can do at once, use AIMD on
requests in flight with a latency target. I haven't tested a server that handles several requests in parallel,
larger models, or longer outputs.

## Chaos test with three instances

`scripts/chaos-multi-instance.sh` starts three instances behind nginx on one PostgreSQL, submits 1,000 prompts,
kills one instance with `kill -9` every 10 seconds (five times) and restarts it. When the job is done it checks
the database:

| Check | Result |
|---|---|
| tasks finished | 1,000 of 1,000 |
| tasks saved twice | 0 |
| results stored | 1,000, one per task |
| budget reservations or job slots left behind | none |
| attempts left open | none |
| tasks taken over after a lease expired | 11 |
| late writes rejected by the lease check | 0 |
| attempts made by each instance | 368, 347, 369 |

Every check passed. No late write needed rejecting in this run, because a killed instance never came back in
the middle of a call. `WorkerProcessingIntegrationTest` covers that case directly.

## Caveats

- The app, the database and the benchmark client all ran on one laptop and shared its CPU.
- Sleep corrupts the server's timings. Run under `caffeinate -i` on a Mac.
- The mock limits requests per second, not tokens per minute as many hosted APIs do.
- The fixed limits were chosen knowing the mock's settings, which a real client rarely does. That makes the
  comparison harder for AIMD, not easier.
- The real-model results come from one small model on one machine.
