#!/usr/bin/env bash
# Chaos test: three BatchForge instances behind nginx share one PostgreSQL. While a batch runs, random instances
# are killed with SIGKILL (no graceful shutdown) and restarted. Afterwards the database is checked for the
# invariants that matter: every task finished, none was committed twice, nothing is left reserved or open.
#
#   ./scripts/chaos-multi-instance.sh                 # 5 kills, one every 10 s
#   KILLS=8 INTERVAL=6 ./scripts/chaos-multi-instance.sh
#
# Stop the single-instance stack first (docker compose down): both use port 8080.
set -euo pipefail

COMPOSE="docker compose -f docker-compose.cluster.yml"
BASE=${BASE:-http://localhost:8080/api/v1}
FILE=${FILE:-samples/prompts.jsonl}
KILLS=${KILLS:-5}
INTERVAL=${INTERVAL:-10}

q() { $COMPOSE exec -T postgres psql -U batchforge -d batchforge -At -c "$1"; }
field() { sed -E "s/.*\"$1\":\"?([^\",}]*)\"?.*/\1/"; }

echo "Starting the cluster (3 instances + nginx + PostgreSQL)..."
$COMPOSE up --build -d
until curl -sf "$BASE/health" > /dev/null; do sleep 2; done
for app in app1 app2 app3; do
  until $COMPOSE exec -T "$app" bash -c 'exec 3<>/dev/tcp/127.0.0.1/8080' 2>/dev/null; do sleep 2; done
done
echo "All instances are up."

JOB=$(curl -s -X POST "$BASE/jobs" -F "file=@$FILE" -F "maxBudgetUsd=100" -F "maxConcurrency=30" \
        -F "cacheEnabled=false" -F "name=chaos" | field jobId)
echo "Submitted job $JOB"

status() { curl -s "$BASE/jobs/$JOB" | field status; }
progress() { curl -s "$BASE/jobs/$JOB" | field progressPercentage; }

for i in $(seq 1 "$KILLS"); do
  sleep "$INTERVAL"
  s=$(status)
  if [[ "$s" == COMPLETED* ]]; then break; fi
  victim="app$(( (RANDOM % 3) + 1 ))"
  echo "[$(date +%T)] kill -9 $victim  (job $s, $(progress)% done)"
  $COMPOSE kill -s SIGKILL "$victim" > /dev/null
  sleep 3
  $COMPOSE start "$victim" > /dev/null
done

echo "Waiting for the job to finish (orphaned leases expire after 30 s and are requeued)..."
until [[ "$(status)" == COMPLETED* ]]; do sleep 3; done
echo "Job finished: $(status)"
echo

FAILED=0
check() {
  if [[ "$2" == "$3" ]]; then echo "PASS  $1 ($2)"; else echo "FAIL  $1: got '$2', expected '$3'"; FAILED=1; fi
}
TOTAL=$(q "SELECT total_tasks FROM jobs WHERE id = '$JOB'")
SUCCEEDED=$(q "SELECT count(*) FROM tasks WHERE job_id = '$JOB' AND status = 'SUCCEEDED'")
check "every task reached a final state" \
  "$(q "SELECT count(*) FROM tasks WHERE job_id = '$JOB' AND status IN ('SUCCEEDED', 'DEAD_LETTER')")" "$TOTAL"
check "no task was committed twice" \
  "$(q "SELECT count(*) FROM (SELECT task_id FROM task_attempts WHERE job_id = '$JOB' AND outcome = 'SUCCEEDED'
        GROUP BY task_id HAVING count(*) > 1) d")" "0"
check "exactly one result per succeeded task" \
  "$(q "SELECT count(*) FROM task_results r JOIN tasks t ON t.id = r.task_id WHERE t.job_id = '$JOB'")" "$SUCCEEDED"
check "no budget reservation or slot leaked" \
  "$(q "SELECT reserved_cost_usd = 0 AND running_tasks = 0 FROM jobs WHERE id = '$JOB'")" "t"
check "no attempt left open" \
  "$(q "SELECT count(*) FROM task_attempts WHERE job_id = '$JOB' AND outcome = 'IN_PROGRESS'")" "0"

echo
echo "Recovered from crashes (lease expired, task requeued): $(q "SELECT count(*) FROM task_attempts
      WHERE job_id = '$JOB' AND outcome = 'LEASE_EXPIRED'")"
echo "Late results rejected by fencing (worker finished after losing its lease): $(q "SELECT count(*)
      FROM task_attempts WHERE job_id = '$JOB' AND outcome = 'LEASE_LOST'")"
echo "Attempts per instance:"
q "SELECT '  ' || split_part(worker_id, '-', 1) || ': ' || count(*) FROM task_attempts WHERE job_id = '$JOB'
   GROUP BY split_part(worker_id, '-', 1) ORDER BY 1"
echo
if [[ "$FAILED" == "0" ]]; then echo "ALL CHECKS PASSED"; else echo "SOME CHECKS FAILED"; fi
echo "Stop the cluster with: $COMPOSE down"
exit "$FAILED"
