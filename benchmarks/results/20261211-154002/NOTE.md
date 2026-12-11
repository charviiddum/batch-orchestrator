# Note on this run (benchmark v2)

The **Pauses** column in `summary.md` / `providerPauses` in `runs.csv` is wrong: the gate's pause counter was
never reset between scenarios, so each value is cumulative since the application started (hence the identical
± 801 spread, and non-zero values for scenarios that never pause). It has been fixed: the counter now resets with
the rest of the controller state at the start of every scenario.

The true per-run pause counts can be recovered from the cumulative values: each repeat adds 617 + 25 + 128 + 31 =
801, which equals the 429 counts of the four `…_pause` scenarios. Every 429 started or extended a pause:

| Scenario | Pauses per run |
|---|---:|
| Fixed 16, backoff + provider pause | 617 |
| AIMD, ceil + provider pause | 25 |
| Fixed 4 + provider pause | 128 |
| AIMD, ceil + provider pause (step) | 31 |
| all scenarios without the pause | 0 |

All other columns are unaffected. No run had a clock warning (the benchmark ran under `caffeinate -i`).
