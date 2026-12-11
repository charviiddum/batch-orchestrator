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

# Named subsets for --only.
SETS = {
    "v1": "fixed16_immediate,fixed16_backoff,fixed2_tuned,adaptive_floor,adaptive_ceil,step_fixed4,step_adaptive",
    "v2": "fixed16_backoff,fixed16_backoff_pause,adaptive_ceil,adaptive_ceil_pause,"
          "step_fixed4,step_fixed4_pause,step_adaptive,step_adaptive_pause",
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

    job = api.submit(dataset, {
        "name": f"bench-{sc['name']}-{repeat}",
        "model": "mock-gpt",
        "maxBudgetUsd": "1000",
        "maxConcurrency": "20",
        "maxAttempts": str(args.max_attempts),
        "cacheEnabled": "false",
    })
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


def write_markdown(path: Path, agg: list[dict], meta: dict):
    lines = [f"# Benchmark results ({meta['startedAt']})", "",
             f"- Tasks per run: {meta['tasks']}; repeats: {meta['repeat']}; dataset: `{meta['dataset']}`",
             f"- Mock provider: {json.dumps(BASE_MOCK)}",
             "- Cache disabled for every run. Values are means; ± is the sample standard deviation when repeat > 1.",
             "- Completion time is measured by the benchmark client; runs where the server's clock disagreed by "
             "more than 2 s (machine sleep) are marked with ⚠.",
             ""]
    for group, title in (("steady", "Steady provider limit: 10 req/s"),
                         ("step", "Provider limit drops 20 → 5 req/s after 40% of the job")):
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
    try:
        import matplotlib
        matplotlib.use("Agg")
        import matplotlib.pyplot as plt
        from matplotlib.ticker import MaxNLocator
    except ImportError:
        print("matplotlib not installed: pip install -r benchmarks/requirements.txt, then "
              f"python3 benchmarks/run_benchmark.py --plot-only {run_dir}")
        return

    agg = aggregate(read_csv(run_dir / "runs.csv"))
    series = read_csv(run_dir / "timeseries.csv")
    color = {}
    for group in ("steady", "step"):
        members = [a["scenario"] for a in agg if a["group"] == group]
        if len(members) > len(SERIES):
            sys.exit(f"{len(members)} scenarios in group '{group}': more than {len(SERIES)} colours; use --only")
        color.update({name: SERIES[i] for i, name in enumerate(members)})
    plt.rcParams.update({"font.size": 10, "axes.titlesize": 11, "axes.titleweight": "bold",
                         "axes.titlecolor": INK, "axes.labelcolor": INK_MUTED})

    # 1. Steady-state comparison: three single-measure bar charts (no dual axes).
    steady = [a for a in agg if a["group"] == "steady"]
    if steady:
        panels = [("completionSeconds", "Completion time (s), lower is better", False),
                  ("throughputTasksPerSec", "Throughput (tasks/s), higher is better", False),
                  ("rateLimited429", "HTTP 429 responses (log scale)", True)]
        fig, axes = plt.subplots(1, 3, figsize=(15, 4.8))
        labels = [a["label"] for a in steady]
        for ax, (key, title, log) in zip(axes, panels):
            values = [a[key] or 0 for a in steady]
            errors = [a[key + "Sd"] for a in steady] if any(a["n"] > 1 for a in steady) else None
            ys = range(len(steady))
            ax.barh(ys, [max(v, 0.5) if log else v for v in values], xerr=errors, height=0.6,
                    color=[color[a["scenario"]] for a in steady], edgecolor="white", linewidth=2,
                    error_kw={"ecolor": INK_MUTED, "elinewidth": 1})
            ax.set_yticks(list(ys), labels if ax is axes[0] else [""] * len(labels), color=INK)
            ax.invert_yaxis()
            if log:
                ax.set_xscale("log")
            ax.set_title(title, loc="left")
            for y, v in zip(ys, values):
                ax.text(max(v, 0.5) if log else v, y, "  " + fmt(v, key), va="center", fontsize=9, color=INK)
            _style(ax)
            ax.grid(axis="y", visible=False)
            ax.grid(axis="x", color=GRID, linewidth=0.8)
            ax.margins(x=0.25)
        fig.suptitle("Steady provider limit (10 req/s): fixed vs adaptive concurrency", x=0.01, ha="left",
                     fontweight="bold", color=INK)
        fig.tight_layout()
        fig.savefig(run_dir / "steady_comparison.png", dpi=150)
        plt.close(fig)

    # 2. Concurrency limit over time, steady group (first repeat of each scenario).
    def lines(scenarios, key):
        out = {}
        for s in series:
            if s["scenario"] in scenarios and s["repeat"] == "0":
                out.setdefault(s["scenario"], ([], []))
                out[s["scenario"]][0].append(float(s["t"]))
                out[s["scenario"]][1].append(float(s[key]))
        return out

    def draw(ax, data, ylabel, step_line=None):
        for name, (xs, ys) in data.items():
            label = next(a["label"] for a in agg if a["scenario"] == name)
            ax.step(xs, ys, where="post", linewidth=2, color=color[name], label=label)
        if step_line is not None:
            ax.axvline(step_line, color=INK_MUTED, linewidth=1, linestyle="--")
            ax.text(step_line, ax.get_ylim()[1], " provider limit drops", color=INK_MUTED, fontsize=9, va="top")
        ax.set_ylabel(ylabel)
        ax.yaxis.set_major_locator(MaxNLocator(integer=True))
        _style(ax)

    config = json.loads((run_dir / "config.json").read_text())
    adaptive = {sc["name"] for sc in config["scenarios"] if sc["concurrency"]["mode"] == "ADAPTIVE"}
    steady_adaptive = {a["scenario"] for a in steady} & adaptive
    if steady_adaptive:
        mock = {**config["baseMock"]}
        ideal = mock["rateLimitPerSecond"] * mock["latencyMeanMs"] / 1000.0
        fig, ax = plt.subplots(figsize=(11, 4.2))
        draw(ax, lines(steady_adaptive, "limit"), "in-flight limit")
        ax.axhline(ideal, color=INK_MUTED, linewidth=1, linestyle="--")
        ax.text(ax.get_xlim()[1], ideal, f" rate limit x mean latency = {ideal:g}", color=INK_MUTED, fontsize=9,
                va="bottom", ha="right")
        ax.set_ylim(0, max(ax.get_ylim()[1], ideal + 1))
        ax.set_xlabel("seconds since submission")
        ax.set_title("AIMD in-flight limit over time (steady 10 req/s)", loc="left")
        ax.legend(frameon=False, fontsize=9, ncol=3, loc="upper left", bbox_to_anchor=(0, -0.18))
        fig.tight_layout()
        fig.savefig(run_dir / "steady_concurrency.png", dpi=150)
        plt.close(fig)

    # 3. Step change: progress and limit, stacked panels sharing the time axis.
    step = [a for a in agg if a["group"] == "step"]
    if step:
        runs = {r["scenario"]: r for r in read_csv(run_dir / "runs.csv") if r["repeat"] == "0"}
        step_times = [float(runs[a["scenario"]]["stepAtSeconds"]) for a in step
                      if runs.get(a["scenario"], {}).get("stepAtSeconds")]
        step_line = statistics.mean(step_times) if step_times else None
        fig, (top, bottom) = plt.subplots(2, 1, figsize=(11, 7), sharex=True)
        names = {a["scenario"] for a in step}
        draw(top, lines(names, "completed"), "tasks completed", step_line)
        top.set_title("Provider limit drops 20 → 5 req/s after 40% of the job", loc="left")
        top.legend(frameon=False, fontsize=9, loc="upper left")
        draw(bottom, lines(names, "limit"), "in-flight limit", step_line)
        bottom.set_xlabel("seconds since submission")
        fig.tight_layout()
        fig.savefig(run_dir / "step_change.png", dpi=150)
        plt.close(fig)

    print(f"Charts written to {run_dir}")


# ---------------------------------------------------------------------------------------------- main


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--base-url", default="http://localhost:8080/api/v1")
    parser.add_argument("--dataset", default="samples/prompts.jsonl")
    parser.add_argument("--tasks", type=int, default=1000, help="use the first N lines of the dataset")
    parser.add_argument("--repeat", type=int, default=1)
    parser.add_argument("--only", default="", help="comma-separated scenario names, or a set: v1, v2")
    parser.add_argument("--max-attempts", type=int, default=10)
    parser.add_argument("--sample-interval", type=float, default=0.5)
    parser.add_argument("--timeout", type=float, default=900, help="seconds per scenario")
    parser.add_argument("--out", default="benchmarks/results")
    parser.add_argument("--plot-only", metavar="RUN_DIR")
    args = parser.parse_args()

    if args.plot_only:
        plot(Path(args.plot_only))
        return

    api = Api(args.base_url)
    try:
        api.get("/health")
    except Exception as e:  # noqa: BLE001
        sys.exit(f"BatchForge is not reachable at {args.base_url} ({e}). Start it with: docker compose up -d")

    scenarios = SCENARIOS
    if args.only:
        wanted = {s.strip() for s in SETS.get(args.only, args.only).split(",")}
        unknown = wanted - {s["name"] for s in SCENARIOS}
        if unknown:
            sys.exit(f"Unknown scenario(s): {', '.join(sorted(unknown))}")
        scenarios = [s for s in SCENARIOS if s["name"] in wanted]

    if sys.platform == "darwin":
        print("Tip: run under `caffeinate -i` so the Mac cannot sleep mid-run (it corrupts timings).\n", flush=True)

    started = datetime.now()
    run_dir = Path(args.out) / started.strftime("%Y%m%d-%H%M%S")
    run_dir.mkdir(parents=True, exist_ok=True)
    lines = [l for l in Path(args.dataset).read_text().splitlines() if l.strip()][: args.tasks]
    dataset = run_dir / "dataset.jsonl"
    dataset.write_text("\n".join(lines) + "\n")
    meta = {"startedAt": started.isoformat(timespec="seconds"), "tasks": len(lines), "repeat": args.repeat,
            "dataset": args.dataset, "baseMock": BASE_MOCK, "scenarios": scenarios}
    (run_dir / "config.json").write_text(json.dumps(meta, indent=2))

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
