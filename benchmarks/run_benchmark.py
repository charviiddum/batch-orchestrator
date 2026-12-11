#!/usr/bin/env python3
"""
BatchForge benchmark: fixed vs adaptive concurrency against a rate-limited mock provider.

Runs every scenario against a live BatchForge instance (docker compose up), using the admin API to switch
concurrency mode, retry strategy and mock-provider behaviour between runs, so no restart is needed. Every
scenario uses the same dataset, the same mock seed and cacheEnabled=false (otherwise later runs would be
served from the result cache).

Usage:
    python3 benchmarks/run_benchmark.py                      # all scenarios, 1000 tasks each
    python3 benchmarks/run_benchmark.py --tasks 300          # quick run
    python3 benchmarks/run_benchmark.py --repeat 3           # mean +/- sd per scenario
    python3 benchmarks/run_benchmark.py --only adaptive_ceil,fixed2_tuned
    python3 benchmarks/run_benchmark.py --only v3 --repeat 3      # rate-based AIMD vs the v2 strategies
    python3 benchmarks/run_benchmark.py --real-model llama3.2:1b # real model via Ollama (see docs/experiments.md)
    python3 benchmarks/run_benchmark.py --plot-only benchmarks/results/<run-dir>
    caffeinate -i python3 benchmarks/run_benchmark.py ...  # macOS: keep the machine awake (see below)

The runner uses only the Python standard library. Charts need matplotlib (pip install -r benchmarks/requirements.txt);
without it, the CSV/Markdown results are still written and charts can be produced later with --plot-only.

Notes on reproducibility: failure injection in the mock is deterministic per (seed, task, attempt), but the
429 limiter is a wall-clock token bucket and thread scheduling varies, so numbers move a little between runs.
Use --repeat to quantify that. Never report numbers you did not measure.

Timing: completion time is measured by this client (monotonic clock, from submission to the sample where the job
is terminal). The server's figure (job created_at to last completion) is recorded too, and a mismatch above 2 s
is flagged. On macOS the client clock stops while the machine sleeps but the server's clock does not, so a sleep
mid-run shows up as exactly such a mismatch (benchmark v1 had two). Run under `caffeinate -i` to prevent it.
"""
from __future__ import annotations

import argparse
import csv
import json
import statistics
import sys
import time
import urllib.error
import urllib.request
import uuid
from datetime import datetime
from pathlib import Path

# ---------------------------------------------------------------------------------------------- scenarios

BASE_MOCK = {
    "seed": 42,
    "latencyMeanMs": 200,
    "latencyJitterMs": 100,
    "rateLimitPerSecond": 10,
    "retryAfterMs": 1000,
    "transientErrorRate": 0.05,
    "timeoutRate": 0.02,
    "permanentErrorRate": 0.0,
    "timeoutMs": 1500,
}
IMMEDIATE_RETRY = {"baseDelayMs": 0, "maxDelayMs": 0, "honorRetryAfter": False}
BACKOFF_RETRY = {"baseDelayMs": 1000, "maxDelayMs": 30000, "honorRetryAfter": True}

SCENARIOS = [
    # --- steady provider limit (10 req/s, ~200 ms latency => sustainable concurrency ~ 10 x 0.2 = 2)
    {"name": "fixed16_immediate", "group": "steady", "label": "Fixed 16, immediate retry",
     "concurrency": {"mode": "FIXED", "limit": 16}, "retry": IMMEDIATE_RETRY},
    {"name": "fixed16_backoff", "group": "steady", "label": "Fixed 16, backoff + Retry-After",
     "concurrency": {"mode": "FIXED", "limit": 16}, "retry": BACKOFF_RETRY},
    {"name": "fixed2_tuned", "group": "steady", "label": "Fixed 2 (hand-tuned)",
     "concurrency": {"mode": "FIXED", "limit": 2}, "retry": BACKOFF_RETRY},
    {"name": "adaptive_floor", "group": "steady", "label": "AIMD, floor rounding (v1)",
     "concurrency": {"mode": "ADAPTIVE", "limit": 5, "decreaseRounding": "FLOOR"}, "retry": BACKOFF_RETRY},
    {"name": "adaptive_ceil", "group": "steady", "label": "AIMD, ceil rounding",
     "concurrency": {"mode": "ADAPTIVE", "limit": 5, "decreaseRounding": "CEIL"}, "retry": BACKOFF_RETRY},
    # v2: honour Retry-After for the whole client (pause all dispatch), not only for the rejected task
    {"name": "fixed16_backoff_pause", "group": "steady", "label": "Fixed 16, backoff + provider pause",
     "concurrency": {"mode": "FIXED", "limit": 16, "pauseOnRetryAfter": True}, "retry": BACKOFF_RETRY},
    {"name": "adaptive_ceil_pause", "group": "steady", "label": "AIMD, ceil + provider pause",
     "concurrency": {"mode": "ADAPTIVE", "limit": 5, "decreaseRounding": "CEIL", "pauseOnRetryAfter": True},
     "retry": BACKOFF_RETRY},
    # --- provider limit drops from 20 to 5 req/s after 40% of the job (sustainable concurrency 4 -> 1)
    {"name": "step_fixed4", "group": "step", "label": "Fixed 4 (tuned for 20 req/s)",
     "mock": {"rateLimitPerSecond": 20}, "step": {"atFraction": 0.4, "rateLimitPerSecond": 5},
     "concurrency": {"mode": "FIXED", "limit": 4}, "retry": BACKOFF_RETRY},
    {"name": "step_adaptive", "group": "step", "label": "AIMD, ceil rounding",
     "mock": {"rateLimitPerSecond": 20}, "step": {"atFraction": 0.4, "rateLimitPerSecond": 5},
     "concurrency": {"mode": "ADAPTIVE", "limit": 5, "decreaseRounding": "CEIL"}, "retry": BACKOFF_RETRY},
    {"name": "step_fixed4_pause", "group": "step", "label": "Fixed 4 + provider pause",
     "mock": {"rateLimitPerSecond": 20}, "step": {"atFraction": 0.4, "rateLimitPerSecond": 5},
     "concurrency": {"mode": "FIXED", "limit": 4, "pauseOnRetryAfter": True}, "retry": BACKOFF_RETRY},
    {"name": "step_adaptive_pause", "group": "step", "label": "AIMD, ceil + provider pause",
     "mock": {"rateLimitPerSecond": 20}, "step": {"atFraction": 0.4, "rateLimitPerSecond": 5},
     "concurrency": {"mode": "ADAPTIVE", "limit": 5, "decreaseRounding": "CEIL", "pauseOnRetryAfter": True},
     "retry": BACKOFF_RETRY},
]

# v3: AIMD on the request RATE (ADAPTIVE_RATE) instead of the in-flight count
SCENARIOS += [
    {"name": "rate_adaptive_pause", "group": "steady", "label": "AIMD rate + provider pause",
     "concurrency": {"mode": "ADAPTIVE_RATE", "rate": 5.0, "pauseOnRetryAfter": True}, "retry": BACKOFF_RETRY},
    {"name": "rate_adaptive", "group": "steady", "label": "AIMD rate",
     "concurrency": {"mode": "ADAPTIVE_RATE", "rate": 5.0}, "retry": BACKOFF_RETRY},
    {"name": "step_rate_pause", "group": "step", "label": "AIMD rate + provider pause",
     "mock": {"rateLimitPerSecond": 20}, "step": {"atFraction": 0.4, "rateLimitPerSecond": 5},
     "concurrency": {"mode": "ADAPTIVE_RATE", "rate": 5.0, "pauseOnRetryAfter": True}, "retry": BACKOFF_RETRY},
    {"name": "step_rate", "group": "step", "label": "AIMD rate",
     "mock": {"rateLimitPerSecond": 20}, "step": {"atFraction": 0.4, "rateLimitPerSecond": 5},
     "concurrency": {"mode": "ADAPTIVE_RATE", "rate": 5.0}, "retry": BACKOFF_RETRY},
]


def real_scenarios(latency_threshold_ms: int) -> list[dict]:
    """Against a real model server the bottleneck is the server's own queue: latency grows with load."""
    lt = {"latencyThresholdMs": latency_threshold_ms}
    return [
        {"name": "real_fixed1", "group": "real", "label": "Fixed 1",
         "concurrency": {"mode": "FIXED", "limit": 1}, "retry": BACKOFF_RETRY},
        {"name": "real_fixed4", "group": "real", "label": "Fixed 4",
         "concurrency": {"mode": "FIXED", "limit": 4}, "retry": BACKOFF_RETRY},
        {"name": "real_fixed16", "group": "real", "label": "Fixed 16",
         "concurrency": {"mode": "FIXED", "limit": 16}, "retry": BACKOFF_RETRY},
        {"name": "real_adaptive", "group": "real", "label": "AIMD concurrency",
         "concurrency": {"mode": "ADAPTIVE", "limit": 2, **lt}, "retry": BACKOFF_RETRY},
        {"name": "real_rate", "group": "real", "label": "AIMD rate",
         "concurrency": {"mode": "ADAPTIVE_RATE", "rate": 1.0, **lt}, "retry": BACKOFF_RETRY},
    ]


# Named subsets for --only.
SETS = {
    "v1": "fixed16_immediate,fixed16_backoff,fixed2_tuned,adaptive_floor,adaptive_ceil,step_fixed4,step_adaptive",
    "v2": "fixed16_backoff,fixed16_backoff_pause,adaptive_ceil,adaptive_ceil_pause,"
          "step_fixed4,step_fixed4_pause,step_adaptive,step_adaptive_pause",
    "v3": "fixed16_backoff_pause,adaptive_ceil_pause,rate_adaptive_pause,rate_adaptive,"
          "step_fixed4,step_adaptive_pause,step_rate_pause,step_rate",
}

TERMINAL = {"COMPLETED", "COMPLETED_WITH_ERRORS", "FAILED"}

# ---------------------------------------------------------------------------------------------- HTTP


class Api:
    def __init__(self, base: str):
        self.base = base.rstrip("/")

    def _request(self, method: str, path: str, body: bytes | None = None, content_type: str | None = None):
        req = urllib.request.Request(self.base + path, data=body, method=method)
        if content_type:
            req.add_header("Content-Type", content_type)
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                raw = resp.read()
        except urllib.error.HTTPError as e:
            detail = e.read().decode("utf-8", "replace")
            raise RuntimeError(f"{method} {path} -> HTTP {e.code}: {detail}") from None
        return json.loads(raw) if raw else None

    def get(self, path: str):
        return self._request("GET", path)

    def post(self, path: str, payload=None):
        body = json.dumps(payload).encode() if payload is not None else None
        return self._request("POST", path, body, "application/json" if body else None)

    def put(self, path: str, payload):
        return self._request("PUT", path, json.dumps(payload).encode(), "application/json")

    def submit(self, dataset: Path, fields: dict[str, str]):
        boundary = "----batchforge" + uuid.uuid4().hex
        parts = []
        for key, value in fields.items():
            parts.append(f'--{boundary}\r\nContent-Disposition: form-data; name="{key}"\r\n\r\n{value}\r\n'.encode())
        parts.append(
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{dataset.name}"\r\n'
            f"Content-Type: application/x-ndjson\r\n\r\n".encode()
            + dataset.read_bytes() + b"\r\n")
        parts.append(f"--{boundary}--\r\n".encode())
        return self._request("POST", "/jobs", b"".join(parts), f"multipart/form-data; boundary={boundary}")


# ---------------------------------------------------------------------------------------------- running


def wait_until_idle(api: Api, seconds: float = 30.0):
    """Refuse to benchmark while other work is in flight on this instance (it would share the gate)."""
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if api.get("/admin/concurrency")["inFlight"] == 0:
            return
        time.sleep(0.5)
    sys.exit("Another job is still running on this instance. Wait for it to finish (or reset the database: "
             "docker compose down -v && docker compose up -d) and try again.")


def run_scenario(api: Api, sc: dict, dataset: Path, args, repeat: int):
    wait_until_idle(api)
    api.post("/admin/reset")
    mock = {**BASE_MOCK, **sc.get("mock", {})}
    api.put("/admin/mock-provider", mock)
    api.put("/admin/retry", sc["retry"])
    api.put("/admin/concurrency", {"pauseOnRetryAfter": False, **sc["concurrency"]})

    fields = {
        "name": f"bench-{sc['name']}-{repeat}",
        "model": args.real_model or "mock-gpt",
        "maxBudgetUsd": "1000",
        "maxConcurrency": "20",
        "maxAttempts": str(args.max_attempts),
        "cacheEnabled": "false",
    }
    if args.real_model:
        fields["maxOutputTokens"] = str(args.max_output_tokens)
    job = api.submit(dataset, fields)
    job_id = job["jobId"]
    total = job["totalTasks"]
    print(f"  job {job_id} ({total} tasks)", flush=True)

    samples, step_at, client_done = [], None, None
    t0 = time.monotonic()
    while True:
        elapsed = time.monotonic() - t0
        status = api.get(f"/jobs/{job_id}")
        conc = api.get("/admin/concurrency")
        done = status["completedTasks"] + status["failedTasks"]
        samples.append({
            "scenario": sc["name"], "repeat": repeat, "t": round(elapsed, 2),
            "completed": status["completedTasks"], "failed": status["failedTasks"],
            "running": status["runningTasks"], "retryWait": status["retryWaitTasks"],
            "limit": conc["limit"], "inFlight": conc["inFlight"],
            "rate": conc.get("rate") if conc.get("rate") is not None else "",
            "rateLimitSignals": conc["rateLimitSignals"],
        })
        if sc.get("step") and step_at is None and done >= sc["step"]["atFraction"] * total:
            api.put("/admin/mock-provider", {**mock, "rateLimitPerSecond": sc["step"]["rateLimitPerSecond"]})
            step_at = round(elapsed, 2)
            print(f"  provider limit -> {sc['step']['rateLimitPerSecond']} req/s at t={step_at}s", flush=True)
        if status["status"] in TERMINAL:
            client_done = elapsed
            break
        if elapsed > args.timeout:
            api.post(f"/jobs/{job_id}/pause")
            sys.exit(f"Scenario {sc['name']} exceeded {args.timeout}s; job paused.")
        time.sleep(args.sample_interval)

    m = api.get(f"/jobs/{job_id}/metrics")
    snapshot = api.get("/admin/concurrency")
    events = snapshot["recentEvents"]
    server_done = m["elapsedSeconds"]
    clock_warning = abs(server_done - client_done) > 2.0
    if clock_warning:
        print(f"  WARNING: server measured {server_done}s but this client measured {client_done:.1f}s. "
              "The machine probably slept; rerun under `caffeinate -i`.", flush=True)
    row = {
        "scenario": sc["name"], "label": sc["label"], "group": sc["group"], "repeat": repeat, "jobId": job_id,
        "tasks": total, "succeeded": m["succeededTasks"], "deadLetter": m["deadLetterTasks"],
        "completionSeconds": round(client_done, 2),
        "throughputTasksPerSec": round(m["succeededTasks"] / client_done, 3) if client_done else 0,
        "serverCompletionSeconds": server_done, "clockWarning": clock_warning,
        "providerPauses": snapshot.get("pauses", 0),
        "attempts": m["attempts"], "rateLimited429": m["rateLimited"], "retries": m["retries"],
        "wastedAttempts": m["attempts"] - m["succeededTasks"],
        "latencyAvgMs": m["latencyMs"]["avg"], "latencyP50Ms": m["latencyMs"]["p50"],
        "latencyP95Ms": m["latencyMs"]["p95"], "spendUsd": m["spend"]["actualUsd"],
        "limitChanges": len(events) - 1, "stepAtSeconds": step_at,
    }
    print(f"  done in {row['completionSeconds']}s, {row['throughputTasksPerSec']} tasks/s, "
          f"{row['rateLimited429']} x 429, {row['retries']} retries", flush=True)
    return row, samples, {"scenario": sc["name"], "repeat": repeat, "events": events}


def write_csv(path: Path, rows: list[dict]):
    if not rows:
        return
    with path.open("w", newline="") as f:
        writer = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
        writer.writeheader()
        writer.writerows(rows)


def read_csv(path: Path) -> list[dict]:
    with path.open() as f:
        return list(csv.DictReader(f))


# ---------------------------------------------------------------------------------------------- reporting

SUMMARY_METRICS = [
    ("completionSeconds", "Completion (s)"),
    ("throughputTasksPerSec", "Tasks/s"),
    ("rateLimited429", "429s"),
    ("retries", "Retries"),
    ("wastedAttempts", "Wasted attempts"),
    ("providerPauses", "Pauses"),
    ("latencyP95Ms", "p95 latency (ms)"),
    ("spendUsd", "Spend ($)"),
]


def aggregate(rows: list[dict]) -> list[dict]:
    """Mean and sample standard deviation per scenario, preserving scenario order."""
    order, by_name = [], {}
    for r in rows:
        if r["scenario"] not in by_name:
            order.append(r["scenario"])
            by_name[r["scenario"]] = []
        by_name[r["scenario"]].append(r)
    out = []
    for name in order:
        group = by_name[name]
        agg = {"scenario": name, "label": group[0]["label"], "group": group[0]["group"], "n": len(group),
               "clockWarnings": sum(str(g.get("clockWarning")) == "True" for g in group)}
        for key, _ in SUMMARY_METRICS:
            values = [float(g[key]) for g in group if g.get(key) not in ("", None)]
            agg[key] = statistics.mean(values) if values else None
            agg[key + "Sd"] = statistics.stdev(values) if len(values) > 1 else 0.0
        out.append(agg)
    return out


def fmt(value, key):
    if value is None:
        return "-"
    if key in ("rateLimited429", "retries", "wastedAttempts", "providerPauses"):
        return f"{value:,.0f}"
    if key == "spendUsd":
        return f"{value:.4f}"
    return f"{value:,.1f}" if key != "throughputTasksPerSec" else f"{value:.2f}"


GROUP_ORDER = ("steady", "step", "real")


def group_title(group: str, meta: dict) -> str:
    if group == "steady":
        return f"Steady provider limit: {meta.get('baseMock', BASE_MOCK)['rateLimitPerSecond']:g} req/s"
    if group == "step":
        return "Provider limit drops 20 → 5 req/s after 40% of the job"
    return f"Real model: {meta.get('realModel')} (max {meta.get('maxOutputTokens')} output tokens)"


def write_markdown(path: Path, agg: list[dict], meta: dict):
    lines = [f"# Benchmark results ({meta['startedAt']})", "",
             f"- Tasks per run: {meta['tasks']}; repeats: {meta['repeat']}; dataset: `{meta['dataset']}`",
             (f"- Real model `{meta['realModel']}` through the OpenAI-compatible provider"
              if meta.get("realModel") else f"- Mock provider: {json.dumps(BASE_MOCK)}"),
             "- Cache disabled for every run. Values are means; ± is the sample standard deviation when repeat > 1.",
             "- Completion time is measured by the benchmark client; runs where the server's clock disagreed by "
             "more than 2 s (machine sleep) are marked with ⚠.",
             ""]
    for group in GROUP_ORDER:
        title = group_title(group, meta)
        rows = [a for a in agg if a["group"] == group]
        if not rows:
            continue
        lines += [f"## {title}", "", "| Scenario | " + " | ".join(h for _, h in SUMMARY_METRICS) + " |",
                  "|---|" + "---:|" * len(SUMMARY_METRICS)]
        for a in rows:
            cells = []
            for key, _ in SUMMARY_METRICS:
                cell = fmt(a[key], key)
                if a["n"] > 1 and a[key] is not None:
                    cell += f" ± {fmt(a[key + 'Sd'], key)}"
                cells.append(cell)
            flag = " ⚠" if a.get("clockWarnings") else ""
            lines.append(f"| {a['label']}{flag} | " + " | ".join(cells) + " |")
        lines.append("")
    path.write_text("\n".join(lines))


# ---------------------------------------------------------------------------------------------- charts

# Categorical slots in fixed order (reference palette); colour follows the scenario in every chart.
SERIES = ["#257de0", "#f47230", "#00b894", "#f2a600", "#ee7fac", "#008a17", "#6a4ce2", "#ec4647"]
INK, INK_MUTED, GRID = "#1f1f1f", "#6b6b6b", "#e6e6e6"


def _style(ax):
    for side in ("top", "right"):
        ax.spines[side].set_visible(False)
    for side in ("left", "bottom"):
        ax.spines[side].set_color(GRID)
    ax.tick_params(colors=INK_MUTED, labelsize=9, length=0)
    ax.grid(axis="y", color=GRID, linewidth=0.8)
    ax.set_axisbelow(True)


def plot(run_dir: Path):
    """Per group: <group>_comparison.png (bars) and <group>_timeline.png (progress, in-flight limit, rate)."""
    try:
        import matplotlib
        matplotlib.use("Agg")
        import matplotlib.pyplot as plt
        from matplotlib.ticker import MaxNLocator
    except ImportError:
        print("matplotlib not installed: pip install -r benchmarks/requirements.txt, then "
              f"python3 benchmarks/run_benchmark.py --plot-only {run_dir}")
        return

    config = json.loads((run_dir / "config.json").read_text())
    rows = read_csv(run_dir / "runs.csv")
    agg = aggregate(rows)
    series = read_csv(run_dir / "timeseries.csv")
    modes = {sc["name"]: sc["concurrency"]["mode"] for sc in config["scenarios"]}
    first_runs = {r["scenario"]: r for r in rows if r["repeat"] == "0"}
    plt.rcParams.update({"font.size": 10, "axes.titlesize": 11, "axes.titleweight": "bold",
                         "axes.titlecolor": INK, "axes.labelcolor": INK_MUTED})

    for group in GROUP_ORDER:
        members = [a for a in agg if a["group"] == group]
        if not members:
            continue
        if len(members) > len(SERIES):
            print(f"{len(members)} scenarios in group '{group}' exceed {len(SERIES)} colours; skipping its charts")
            continue
        # colour follows the scenario, in fixed slot order within the group (never cycled)
        color = {a["scenario"]: SERIES[i] for i, a in enumerate(members)}
        label = {a["scenario"]: a["label"] for a in members}
        title = group_title(group, config)

        # ---- comparison bars: one measure per panel (no dual axes)
        panels = [("completionSeconds", "Completion time (s), lower is better", False),
                  ("throughputTasksPerSec", "Throughput (tasks/s), higher is better", False),
                  ("rateLimited429", "HTTP 429 responses (log scale)", True)]
        fig, axes = plt.subplots(1, 3, figsize=(15, 0.75 * len(members) + 1.8))
        ys = list(range(len(members)))
        for ax, (key, panel_title, log) in zip(axes, panels):
            values = [a[key] or 0 for a in members]
            errors = [a[key + "Sd"] for a in members] if any(a["n"] > 1 for a in members) else None
            ax.barh(ys, [max(v, 0.5) if log else v for v in values], xerr=errors, height=0.6,
                    color=[color[a["scenario"]] for a in members], edgecolor="white", linewidth=2,
                    error_kw={"ecolor": INK_MUTED, "elinewidth": 1})
            ax.set_yticks(ys, [a["label"] for a in members] if ax is axes[0] else [""] * len(members), color=INK)
            ax.invert_yaxis()
            if log:
                ax.set_xscale("log")
            ax.set_title(panel_title, loc="left")
            for y, v in zip(ys, values):
                ax.text(max(v, 0.5) if log else v, y, "  " + fmt(v, key), va="center", fontsize=9, color=INK)
            _style(ax)
            ax.grid(axis="y", visible=False)
            ax.grid(axis="x", color=GRID, linewidth=0.8)
            ax.margins(x=0.25)
        fig.suptitle(title, x=0.01, ha="left", fontweight="bold", color=INK)
        fig.tight_layout()
        fig.savefig(run_dir / f"{group}_comparison.png", dpi=150)
        plt.close(fig)

        # ---- timeline (first repeat): progress, in-flight limit (ADAPTIVE), rate (ADAPTIVE_RATE)
        def lines(names, key):
            out = {}
            for row in series:
                if row["scenario"] in names and row["repeat"] == "0" and row.get(key, "") != "":
                    xs, vs = out.setdefault(row["scenario"], ([], []))
                    xs.append(float(row["t"]))
                    vs.append(float(row[key]))
            return out

        names = [a["scenario"] for a in members]
        adaptive = [n for n in names if modes.get(n) == "ADAPTIVE"]
        rated = [n for n in names if modes.get(n) == "ADAPTIVE_RATE"]
        panel_specs = [("completed", names, "tasks completed")]
        if adaptive:
            panel_specs.append(("limit", adaptive, "in-flight limit (AIMD concurrency)"))
        if rated:
            panel_specs.append(("rate", rated, "client rate, req/s (AIMD rate)"))
        steps = [float(first_runs[n]["stepAtSeconds"]) for n in names
                 if first_runs.get(n, {}).get("stepAtSeconds") not in (None, "")]
        step_at = statistics.mean(steps) if steps else None

        fig, axes = plt.subplots(len(panel_specs), 1, figsize=(11, 3.2 * len(panel_specs) + 0.6), sharex=True,
                                 squeeze=False)
        for ax, (key, members_for_panel, ylabel) in zip(axes[:, 0], panel_specs):
            for name, (xs, vs) in lines(set(members_for_panel), key).items():
                ax.step(xs, vs, where="post", linewidth=2, color=color[name], label=label[name])
            if key == "rate" and group == "steady":
                limit = config.get("baseMock", BASE_MOCK)["rateLimitPerSecond"]
                ax.axhline(limit, color=INK_MUTED, linewidth=1, linestyle="--")
                ax.text(ax.get_xlim()[1], limit, f"provider limit {limit:g} req/s ", color=INK_MUTED, fontsize=9,
                        va="bottom", ha="right")
            if key == "rate" and group == "step" and step_at is not None:
                x_end = ax.get_xlim()[1]
                ax.hlines([20, 5], [0, step_at], [step_at, x_end], colors=INK_MUTED, linewidth=1,
                          linestyles="--")
                ax.text(x_end, 5, "provider limit ", color=INK_MUTED, fontsize=9, va="bottom", ha="right")
            if step_at is not None:
                ax.axvline(step_at, color=INK_MUTED, linewidth=1, linestyle=":")
            ax.set_ylabel(ylabel)
            if key != "completed":
                ax.yaxis.set_major_locator(MaxNLocator(integer=(key == "limit")))
                ax.set_ylim(bottom=0)
            _style(ax)
            ax.legend(frameon=False, fontsize=9, loc="upper left")
        axes[0, 0].set_title(title + (" (dotted line: provider limit drops)" if step_at else ""), loc="left")
        axes[-1, 0].set_xlabel("seconds since submission")
        fig.tight_layout()
        fig.savefig(run_dir / f"{group}_timeline.png", dpi=150)
        plt.close(fig)

    print(f"Charts written to {run_dir}")


# ---------------------------------------------------------------------------------------------- main


def warm_up(api: Api, dataset: Path, args):
    """Real models load lazily (seconds): run a tiny job first so the first scenario is not penalised."""
    lines = [l for l in dataset.read_text().splitlines() if l.strip()][:2]
    tmp = dataset.with_name("warmup.jsonl")
    tmp.write_text("\n".join(lines) + "\n")
    try:
        api.post("/admin/reset")
        job = api.submit(tmp, {"name": "bench-warmup", "model": args.real_model, "maxBudgetUsd": "1000",
                               "maxOutputTokens": str(args.max_output_tokens), "cacheEnabled": "false",
                               "maxAttempts": "2"})
    except RuntimeError as e:
        if "unsupported model" in str(e):
            sys.exit(f"The app has no real provider enabled for '{args.real_model}'. Restart it with "
                     "OPENAI_ENABLED=true (see docs/experiments.md, 'Real model').")
        raise
    finally:
        tmp.unlink()
    deadline = time.monotonic() + 300
    print(f"Warming up {args.real_model} ...", flush=True)
    while time.monotonic() < deadline:
        status = api.get(f"/jobs/{job['jobId']}")
        if status["status"] in TERMINAL:
            if status["failedTasks"]:
                failed = api.get(f"/jobs/{job['jobId']}/tasks?status=DEAD_LETTER")["items"]
                sys.exit(f"Warm-up failed: {failed[0]['lastError'] if failed else 'unknown error'}. "
                         "Is Ollama running and the model pulled?")
            print("  model ready\n", flush=True)
            return
        time.sleep(1)
    sys.exit("Warm-up did not finish within 5 minutes.")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--base-url", default="http://localhost:8080/api/v1")
    parser.add_argument("--dataset", default="samples/prompts.jsonl")
    parser.add_argument("--tasks", type=int, default=None,
                        help="use the first N lines of the dataset (default 1000; 100 with --real-model)")
    parser.add_argument("--repeat", type=int, default=1)
    parser.add_argument("--only", default="", help="comma-separated scenario names, or a set: v1, v2, v3")
    parser.add_argument("--max-attempts", type=int, default=10)
    parser.add_argument("--sample-interval", type=float, default=0.5)
    parser.add_argument("--timeout", type=float, default=900, help="seconds per scenario")
    parser.add_argument("--out", default="benchmarks/results")
    parser.add_argument("--plot-only", metavar="RUN_DIR")
    parser.add_argument("--real-model", metavar="MODEL",
                        help="benchmark a real model through the OpenAI-compatible provider (e.g. llama3.2:1b)")
    parser.add_argument("--max-output-tokens", type=int, default=64, help="with --real-model")
    parser.add_argument("--latency-threshold-ms", type=int, default=2000,
                        help="with --real-model: latency above which the adaptive modes back off")
    args = parser.parse_args()

    if args.plot_only:
        plot(Path(args.plot_only))
        return

    api = Api(args.base_url)
    try:
        api.get("/health")
    except Exception as e:  # noqa: BLE001
        sys.exit(f"BatchForge is not reachable at {args.base_url} ({e}). Start it with: docker compose up -d "
                 "and wait until /api/v1/health answers.")

    if args.real_model:
        available = real_scenarios(args.latency_threshold_ms)
        default_tasks = 100
    else:
        available = SCENARIOS
        default_tasks = 1000
    scenarios = available
    if args.only:
        wanted = {s.strip() for s in SETS.get(args.only, args.only).split(",")}
        unknown = wanted - {s["name"] for s in available}
        if unknown:
            sys.exit(f"Unknown scenario(s): {', '.join(sorted(unknown))}")
        scenarios = [s for s in available if s["name"] in wanted]
    tasks = args.tasks or default_tasks

    if sys.platform == "darwin":
        print("Tip: run under `caffeinate -i` so the Mac cannot sleep mid-run (it corrupts timings).\n", flush=True)

    started = datetime.now()
    run_dir = Path(args.out) / started.strftime("%Y%m%d-%H%M%S")
    run_dir.mkdir(parents=True, exist_ok=True)
    lines = [l for l in Path(args.dataset).read_text().splitlines() if l.strip()][:tasks]
    dataset = run_dir / "dataset.jsonl"
    dataset.write_text("\n".join(lines) + "\n")
    meta = {"startedAt": started.isoformat(timespec="seconds"), "tasks": len(lines), "repeat": args.repeat,
            "dataset": args.dataset, "baseMock": BASE_MOCK, "scenarios": scenarios,
            "realModel": args.real_model, "maxOutputTokens": args.max_output_tokens if args.real_model else None}
    (run_dir / "config.json").write_text(json.dumps(meta, indent=2))

    if args.real_model:
        warm_up(api, dataset, args)

    rows, samples, events = [], [], []
    try:
        for repeat in range(args.repeat):
            for sc in scenarios:
                print(f"[{repeat + 1}/{args.repeat}] {sc['name']}: {sc['label']}", flush=True)
                row, sc_samples, sc_events = run_scenario(api, sc, dataset, args, repeat)
                rows.append(row)
                samples.extend(sc_samples)
                events.append(sc_events)
                write_csv(run_dir / "runs.csv", rows)          # write as we go: partial runs are kept
                write_csv(run_dir / "timeseries.csv", samples)
                (run_dir / "events.json").write_text(json.dumps(events, indent=1))
    finally:
        api.post("/admin/reset")

    write_markdown(run_dir / "summary.md", aggregate(rows), meta)
    dataset.unlink()
    print(f"\nResults: {run_dir}/summary.md")
    print((run_dir / "summary.md").read_text())
    plot(run_dir)


if __name__ == "__main__":
    main()
