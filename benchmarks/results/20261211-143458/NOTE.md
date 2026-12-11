# Note on this run (benchmark v1)

`summary.md` and `runs.csv` in this folder were produced by the v1 runner, which took completion time from the
server (job `created_at` to last completion). During two runs the Mac slept, and the server's wall clock kept
counting while nothing was processed:

| Run | Server-reported | Client-observed (all tasks done) | Evidence |
|---|---:|---:|---|
| `step_fixed4`, repeat 2 | 189.7 s | 154.3 s | 35 s gap between the server and client timelines |
| `step_adaptive`, repeat 3 | 247.1 s | 161.5 s | a 90.7 s gap between consecutive controller events (server clock) while the client saw continuous progress |

All other runs agree within 0.4 s. The corrected figures in `docs/experiments.md` use the client-observed
completion time from `timeseries.csv` for every run. The runner now measures completion on the client, records
the server figure alongside it, flags disagreements above 2 s, and recommends `caffeinate -i` on macOS.

The files in this folder are kept exactly as produced.
