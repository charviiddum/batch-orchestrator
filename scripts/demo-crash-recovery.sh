#!/usr/bin/env bash
# Day-1 exit criterion demo: submit work, SIGKILL the app mid-batch, restart, watch it recover.
# Requires: docker compose stack running (`docker compose up --build -d`), curl.
set -euo pipefail

BASE=${BASE:-http://localhost:8080/api/v1}
FILE=${FILE:-samples/prompts.jsonl}

json_field() { sed -E "s/.*\"$1\":\"?([^\",}]*)\"?.*/\1/"; }

echo "Submitting $FILE ..."
RESPONSE=$(curl -s -X POST "$BASE/jobs" -F "file=@$FILE" -F "maxBudgetUsd=5.00" -F "maxConcurrency=8" -F "cacheEnabled=false")
JOB=$(echo "$RESPONSE" | json_field jobId)
echo "Job: $JOB"

sleep 8
echo "Before crash:"; curl -s "$BASE/jobs/$JOB"; echo

echo "Killing the application (SIGKILL: no graceful shutdown, leases are left behind)..."
docker compose kill -s SIGKILL app
docker compose start app
until curl -sf "$BASE/health" > /dev/null; do sleep 1; done
echo "Application is back. Orphaned leases expire after 30s and the reaper requeues them."

while true; do
  STATUS=$(curl -s "$BASE/jobs/$JOB")
  echo "$STATUS"
  case "$(echo "$STATUS" | json_field status)" in
    COMPLETED|COMPLETED_WITH_ERRORS) break ;;
  esac
  sleep 5
done

echo
echo "Attempts that were recovered from the crash:"
docker compose exec -T postgres psql -U batchforge -d batchforge -c \
  "SELECT outcome, count(*) FROM task_attempts WHERE job_id = '$JOB' GROUP BY outcome ORDER BY outcome;"
