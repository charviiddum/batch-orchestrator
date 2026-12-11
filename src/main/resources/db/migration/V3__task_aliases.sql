-- Input lines whose request is identical to an earlier line of the same job (same idempotency key) are not
-- separate tasks: the provider is called once. Each such line is recorded here, pointing at the task that
-- serves it, so the JSONL export can return one line per input line and nobody loses an id when joining results.
CREATE TABLE task_aliases (
    job_id     UUID  NOT NULL REFERENCES jobs(id) ON DELETE CASCADE,
    line_no    INT   NOT NULL,
    input_data JSONB NOT NULL,
    task_id    UUID  NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
    PRIMARY KEY (job_id, line_no)
);

CREATE INDEX idx_task_aliases_task ON task_aliases(task_id);
