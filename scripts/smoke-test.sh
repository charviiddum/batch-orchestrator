#!/usr/bin/env bash
# End-to-end smoke test of the Docker image (also run by CI): build and start the stack, submit a small job with
# two poison inputs, wait for it to finish, and check the JSONL export.
set -euo pipefail

BASE=${BASE:-http://localhost:8080/api/v1}
field() { sed -E "s/.*\"$1\":\"?([^\",}]*)\"?.*/\1/"; }
fail() { echo "SMOKE TEST FAILED: $1"; docker compose logs app --tail 100 || true; exit 1; }

docker compose up --build -d
echo "Waiting for the application..."
for _ in $(seq 1 90); do curl -sf "$BASE/health" > /dev/null && break; sleep 2; done
curl -sf "$BASE/health" > /dev/null || fail "application did not become healthy"

JOB=$(curl -sf -X POST "$BASE/jobs" -F "file=@samples/with_poison.jsonl" -F "maxBudgetUsd=1" -F "cacheEnabled=false" -F "maxAttempts=10" \
      | field jobId)
echo "Submitted job $JOB"
STATUS=""
for _ in $(seq 1 90); do
  STATUS=$(curl -sf "$BASE/jobs/$JOB" | field status)
  [[ "$STATUS" == COMPLETED* ]] && break
  sleep 2
done
[[ "$STATUS" == "COMPLETED_WITH_ERRORS" ]] || fail "expected COMPLETED_WITH_ERRORS, got '$STATUS'"

EXPORT=$(curl -sf "$BASE/jobs/$JOB/results.jsonl")
LINES=$(printf '%s\n' "$EXPORT" | grep -c '"line"')
DEAD=$(printf '%s\n' "$EXPORT" | grep -c '"status":"DEAD_LETTER"' || true)
[[ "$LINES" -eq 20 ]] || fail "expected 20 exported lines, got $LINES"
[[ "$DEAD" -eq 2 ]] || fail "expected 2 dead-lettered poison inputs, got $DEAD"

curl -sf "$BASE/jobs/$JOB/metrics" > /dev/null || fail "metrics endpoint"
echo "SMOKE TEST PASSED (job $JOB: 18 succeeded, 2 poison inputs dead-lettered, 20 lines exported)"
