"""Compare candidate controllers with the calibrated model (see docs/experiments.md, v3). Run: python3 docs/simulation/compare_strategies.py"""
import sys
sys.path.insert(0, str(__import__("pathlib").Path(__file__).parent))
from sim import Strategy, avg
STEP = (20.0, 5.0, 0.4)
seeds = (1, 2, 3, 4, 5)
cands = {
    "fixed4 (baseline)":                 Strategy("f4", limit=4),
    "fixed16 + pause (baseline)":        Strategy("f16p", limit=16, pause=True),
    "AIMD conc + pause (current dflt)":  Strategy("ap", mode="ADAPTIVE", pause=True),
    "A slowstart+measured cd1":          Strategy("A", mode="RATE", slow_start=True, measured_dec=True, rate_dec=0.75, rate_inc=0.5, rate_window=10, rate_cooldown=1.0),
    "A + pause":                         Strategy("Ap", mode="RATE", slow_start=True, measured_dec=True, rate_dec=0.75, rate_inc=0.5, rate_window=10, rate_cooldown=1.0, pause=True),
    "B slowstart dec.75 cd2":            Strategy("B", mode="RATE", slow_start=True, rate_dec=0.75, rate_inc=1.0, rate_window=10, rate_cooldown=2.0),
    "C slowstart+measured inc1 cd1":     Strategy("C", mode="RATE", slow_start=True, measured_dec=True, rate_dec=0.75, rate_inc=1.0, rate_window=10, rate_cooldown=1.0),
}
print(f"{'strategy':34s} {'step s':>8s} {'step 429':>9s} | {'steady s':>9s} {'steady 429':>10s}")
for name, st in cands.items():
    s1, n1 = avg(st, STEP, seeds=seeds)
    s2, n2 = avg(st, None, seeds=seeds)
    print(f"{name:34s} {s1:8.1f} {n1:9.0f} | {s2:9.1f} {n2:10.0f}")
