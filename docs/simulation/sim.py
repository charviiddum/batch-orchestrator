"""
Time-stepped model of BatchForge + the mock provider, used to tune a rate-based AIMD controller before writing
Java. Calibrated against benchmark v1/v2 measurements (see CALIBRATION at the bottom).

Model:
  provider: token bucket (capacity = max(1, rate)), 429 if empty (instant), else latency U(100,300) ms;
            5% transient (retry with backoff), 2% timeout (1.5 s, retry with backoff).
            At the step, the bucket is replaced by a fresh one (as MockLlmProvider.configure does).
  client:   20 worker threads; each loop: wait for gate (concurrency limit, pause) [+ client rate token],
            claim oldest eligible task, call provider; DB overhead per attempt = base + k * active slots.
            Idle (nothing eligible) -> sleep 200 ms. 429 -> task waits Retry-After (1 s), attempt refunded,
            slot immediately loops ("slot hopping").
"""
import heapq
import math
import random
from dataclasses import dataclass, field


@dataclass
class Strategy:
    name: str
    mode: str = "FIXED"            # FIXED | ADAPTIVE | RATE
    limit: int = 16
    pause: bool = False
    immediate_retry: bool = False
    # concurrency AIMD
    window: int = 20
    cooldown: float = 2.0
    # rate AIMD
    rate0: float = 5.0
    rate_min: float = 0.5
    rate_max: float = 200.0
    rate_inc: float = 0.5          # req/s added per success window
    rate_window: int = 20
    rate_dec: float = 0.5          # factor on 429
    rate_cooldown: float = 2.0
    burst_s: float = 0.2           # client bucket capacity in seconds of rate
    rate_inc_mode: str = "add"     # add | mult
    rate_inc_mult: float = 1.05
    slow_start: bool = False       # double the rate per window until the first 429
    measured_dec: bool = False     # on 429: rate = accepted-in-last-second x measured_factor
    measured_factor: float = 0.95


@dataclass
class Result:
    name: str
    seconds: float
    rate_limited: int
    attempts: int
    trace: list = field(default_factory=list)


def simulate(st: Strategy, step=None, tasks=1000, rps=10.0, seed=1, dt=0.001, overhead_base=0.008,
             overhead_k=0.001, trace_every=0.5):
    rng = random.Random(seed)
    # provider bucket
    p_rate = rps if step is None else step[0]
    p_cap = max(1.0, p_rate)
    p_tokens = p_cap
    stepped = step is None

    eligible = list(range(tasks))            # heap of task ids
    heapq.heapify(eligible)
    waiting = []                             # (due, id)
    attempt = [0] * tasks
    done = 0

    W = 20
    w_state = ["ready"] * W                  # ready | busy | sleep
    w_until = [0.0] * W
    w_task = [None] * W
    w_outcome = [None] * W
    w_latency = [0.0] * W
    inflight = 0

    limit = st.limit if st.mode != "RATE" else W
    if st.mode == "ADAPTIVE":
        limit = 5
    paused_until = 0.0
    last_dec = -1e9
    window_succ = 0
    # client rate limiter (RATE mode)
    c_rate = st.rate0
    c_tokens = 1.0
    last_rate_dec = -1e9
    rwin = 0
    in_slow_start = st.slow_start
    accepted_times = []            # start times of provider calls that were NOT rejected

    t = 0.0
    n429 = 0
    attempts = 0
    trace = []
    next_trace = 0.0

    while done < tasks:
        # provider refill
        p_tokens = min(p_cap, p_tokens + p_rate * dt)
        if st.mode == "RATE":
            c_cap = max(1.0, c_rate * st.burst_s)
            c_tokens = min(c_cap, c_tokens + c_rate * dt)
        while waiting and waiting[0][0] <= t:
            _, tid = heapq.heappop(waiting)
            heapq.heappush(eligible, tid)

        for w in range(W):
            if w_state[w] == "sleep" and w_until[w] <= t:
                w_state[w] = "ready"
            if w_state[w] == "busy" and w_until[w] <= t:
                # complete
                tid, outcome = w_task[w], w_outcome[w]
                inflight -= 1
                w_state[w] = "ready"
                if outcome == "ok":
                    done += 1
                    if st.mode == "ADAPTIVE":
                        window_succ += 1
                        if window_succ >= st.window:
                            window_succ = 0
                            limit = min(W, limit + 1)
                    elif st.mode == "RATE":
                        rwin += 1
                        if rwin >= st.rate_window:
                            rwin = 0
                            if in_slow_start:
                                c_rate = min(st.rate_max, c_rate * 2)
                            elif st.rate_inc_mode == "add":
                                c_rate = min(st.rate_max, c_rate + st.rate_inc)
                            else:
                                c_rate = min(st.rate_max, c_rate * st.rate_inc_mult)
                elif outcome == "429":
                    n429 += 1
                    attempt[tid] -= 1
                    delay = 0.0 if st.immediate_retry else 1.0
                    heapq.heappush(waiting, (t + delay, tid))
                    if st.pause:
                        paused_until = max(paused_until, t + 1.0)
                    if st.mode == "ADAPTIVE" and t - last_dec >= st.cooldown:
                        last_dec = t
                        window_succ = 0
                        limit = max(1, min(limit - 1, math.ceil(limit * 0.5)))
                    if st.mode == "RATE" and t - last_rate_dec >= st.rate_cooldown:
                        last_rate_dec = t
                        rwin = 0
                        in_slow_start = False
                        if st.measured_dec:
                            while accepted_times and accepted_times[0] < t - 1.0:
                                accepted_times.pop(0)
                            measured = len(accepted_times) * st.measured_factor
                            c_rate = max(st.rate_min, min(c_rate * st.rate_dec if st.rate_dec < 1 else c_rate,
                                                          measured) if measured > 0 else c_rate * st.rate_dec)
                        else:
                            c_rate = max(st.rate_min, c_rate * st.rate_dec)
                else:  # transient / timeout
                    a = attempt[tid]
                    if a >= 10:
                        done += 1
                    else:
                        if st.immediate_retry:
                            delay = 0.0
                        else:
                            d = min(30.0, 1.0 * (2 ** (a - 1)))
                            delay = rng.uniform(d / 2, d)
                        heapq.heappush(waiting, (t + delay, tid))

            if w_state[w] == "ready":
                if t < paused_until or inflight >= limit:
                    continue
                if st.mode == "RATE":
                    if c_tokens < 1.0:
                        continue
                if not eligible:
                    w_state[w] = "sleep"
                    w_until[w] = t + 0.2
                    continue
                if st.mode == "RATE":
                    c_tokens -= 1.0
                tid = heapq.heappop(eligible)
                attempt[tid] += 1
                attempts += 1
                inflight += 1
                overhead = overhead_base + overhead_k * inflight
                # provider decision at arrival
                if p_tokens >= 1.0:
                    p_tokens -= 1.0
                    if st.mode == "RATE" and st.measured_dec:
                        accepted_times.append(t)
                    r = rng.random()
                    if r < 0.02:
                        outcome, lat = "fail", 1.5
                    elif r < 0.07:
                        outcome, lat = "fail", rng.uniform(0.1, 0.3)
                    else:
                        outcome, lat = "ok", rng.uniform(0.1, 0.3)
                else:
                    outcome, lat = "429", 0.0
                w_state[w] = "busy"
                w_until[w] = t + overhead + lat
                w_task[w] = tid
                w_outcome[w] = outcome

        if not stepped and done >= step[2] * tasks:
            stepped = True
            p_rate = step[1]
            p_cap = max(1.0, p_rate)
            p_tokens = p_cap
        if t >= next_trace:
            trace.append((round(t, 2), done, limit, round(c_rate, 2) if st.mode == "RATE" else None))
            next_trace += trace_every
        t += dt
        if t > 2000:
            break
    return Result(st.name, round(t, 1), n429, attempts, trace)


def avg(st, step=None, seeds=(1, 2, 3), **kw):
    rs = [simulate(st, step=step, seed=s, **kw) for s in seeds]
    return (sum(r.seconds for r in rs) / len(rs), sum(r.rate_limited for r in rs) / len(rs))


if __name__ == "__main__":
    STEP = (20.0, 5.0, 0.4)
    CALIBRATION = [  # name, strategy, step, measured seconds, measured 429s
        ("fixed16 immediate", Strategy("f16i", limit=16, immediate_retry=True), None, 106.8, 74574),
        ("fixed16 backoff", Strategy("f16b", limit=16), None, 108.0, 44786),
        ("fixed2", Strategy("f2", limit=2), None, 126.0, 0),
        ("AIMD ceil", Strategy("aimd", mode="ADAPTIVE"), None, 109.8, 986),
        ("fixed16 + pause", Strategy("f16p", limit=16, pause=True), None, 110.8, 617),
        ("AIMD + pause", Strategy("aimdp", mode="ADAPTIVE", pause=True), None, 115.1, 25),
        ("step fixed4", Strategy("sf4", limit=4), STEP, 153.2, 33386),
        ("step AIMD", Strategy("sa", mode="ADAPTIVE"), STEP, 162.0, 2589),
        ("step fixed4 + pause", Strategy("sf4p", limit=4, pause=True), STEP, 166.6, 128),
        ("step AIMD + pause", Strategy("sap", mode="ADAPTIVE", pause=True), STEP, 175.0, 31),
    ]
    print(f"{'scenario':22s} {'sim s':>7s} {'real s':>7s} {'err':>6s} | {'sim 429':>8s} {'real 429':>8s}")
    for name, st, step, real_s, real_429 in CALIBRATION:
        s, n = avg(st, step)
        print(f"{name:22s} {s:7.1f} {real_s:7.1f} {100 * (s - real_s) / real_s:5.1f}% | {n:8.0f} {real_429:8d}")
