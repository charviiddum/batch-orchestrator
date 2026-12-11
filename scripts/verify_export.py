#!/usr/bin/env python3
"""
Strict check of a BatchForge JSONL export against the dataset that produced it (used by smoke-test.sh).

Parses every line as JSON (no grep/sed counting) and verifies that each input line appears exactly once, in
order, with its own id and input, and that the status counts match expectations. Exit code 1 on any mismatch.

    python3 scripts/verify_export.py DATASET.jsonl EXPORT.jsonl --succeeded 18 --dead-letter 2
"""
import argparse
import json
import sys
from collections import Counter


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("dataset")
    ap.add_argument("export")
    ap.add_argument("--succeeded", type=int, required=True)
    ap.add_argument("--dead-letter", type=int, required=True)
    args = ap.parse_args()

    with open(args.dataset, encoding="utf-8") as f:
        inputs = [json.loads(line) for line in f if line.strip()]
    with open(args.export, encoding="utf-8") as f:
        raw = [line for line in f if line.strip()]

    errors = []
    records = []
    for i, line in enumerate(raw, 1):
        try:
            records.append(json.loads(line))
        except json.JSONDecodeError as e:
            errors.append(f"export line {i} is not valid JSON: {e}")
    if errors:
        print("\n".join(errors))
        return 1

    if len(records) != len(inputs):
        errors.append(f"expected {len(inputs)} export records (one per input line), got {len(records)}")
    line_numbers = [r.get("line") for r in records]
    if line_numbers != list(range(1, len(records) + 1)):
        missing = sorted(set(range(1, len(inputs) + 1)) - set(line_numbers))
        errors.append(f"line numbers not 1..{len(inputs)} in order; missing {missing}")
    for r in records:
        n = r.get("line")
        if isinstance(n, int) and 1 <= n <= len(inputs):
            expected = inputs[n - 1]
            if r.get("input") != expected:
                errors.append(f"line {n}: input does not match dataset line {n}")
            if r.get("id") != expected.get("id"):
                errors.append(f"line {n}: id {r.get('id')!r} != dataset id {expected.get('id')!r}")
        status = r.get("status")
        if status == "SUCCEEDED" and not r.get("output"):
            errors.append(f"line {n}: SUCCEEDED without output")
        if status == "DEAD_LETTER" and not r.get("error"):
            errors.append(f"line {n}: DEAD_LETTER without error")

    counts = Counter(r.get("status") for r in records)
    if counts.get("SUCCEEDED", 0) != args.succeeded:
        errors.append(f"expected {args.succeeded} SUCCEEDED, got {counts.get('SUCCEEDED', 0)}")
    if counts.get("DEAD_LETTER", 0) != args.dead_letter:
        errors.append(f"expected {args.dead_letter} DEAD_LETTER, got {counts.get('DEAD_LETTER', 0)}")
    other = {k: v for k, v in counts.items() if k not in ("SUCCEEDED", "DEAD_LETTER")}
    if other:
        errors.append(f"unexpected statuses: {other}")

    if errors:
        print("\n".join(errors))
        return 1
    dups = sum(1 for r in records if r.get("duplicateOfLine") is not None)
    print(f"export OK: {len(records)} records, {counts['SUCCEEDED']} SUCCEEDED, {counts['DEAD_LETTER']} DEAD_LETTER, "
          f"{dups} served by an identical earlier line")
    return 0


if __name__ == "__main__":
    sys.exit(main())
