#!/usr/bin/env bash
# End-to-end smoke test of the Docker image (also run by CI): build and start the stack, submit
# samples/with_poison.jsonl (20 lines: 18 valid prompts and 2 poison inputs, which are identical to each other),
# wait for the job, and verify the JSONL export record by record with scripts/verify_export.py.
set -euo pipefail

BASE=${BASE:-http://localhost:8080/api/v1}
DATASET=samples/with_poison.jsonl
WORK=$(mktemp -d)
json() { python3 -c "import json,sys; print(json.load(sys.stdin)$1)"; }
fail() { echo "SMOKE TEST FAILED: $1"; docker compose logs app --tail 100 || true; exit 1; }
trap 'fail "unexpected error at line $LINENO: $BASH_COMMAND"' ERR

docker compose up --build -d
echo "Waiting for the application..."
for _ in $(seq 1 90); do curl -sf "$BASE/health" > /dev/null && break; sleep 2; done
curl -sf "$BASE/health" > /dev/null || fail "application did not become healthy"

curl -sf -X POST "$BASE/jobs" -F "file=@$DATASET" -F "maxBudgetUsd=1" -F "cacheEnabled=false" -F "maxAttempts=10" \
  > "$WORK/submit.json"
JOB=$(json '["jobId"]' < "$WORK/submit.json")
echo "Submitted job $JOB: $(json '["totalTasks"]' < "$WORK/submit.json") tasks, \
$(json '["duplicatesSkipped"]' < "$WORK/submit.json") identical line(s) served by an earlier task"

STATUS=""
for _ in $(seq 1 90); do
  STATUS=$(curl -sf "$BASE/jobs/$JOB" | json '["status"]')
  [[ "$STATUS" == COMPLETED* ]] && break
  sleep 2
done
[[ "$STATUS" == "COMPLETED_WITH_ERRORS" ]] || fail "expected COMPLETED_WITH_ERRORS, got '$STATUS'"

curl -sf "$BASE/jobs/$JOB/results.jsonl" > "$WORK/export.jsonl"
python3 scripts/verify_export.py "$DATASET" "$WORK/export.jsonl" --succeeded 18 --dead-letter 2 \
  || fail "export verification failed (see above)"

curl -sf "$BASE/jobs/$JOB/metrics" > /dev/null || fail "metrics endpoint"
echo "SMOKE TEST PASSED (job $JOB)"
