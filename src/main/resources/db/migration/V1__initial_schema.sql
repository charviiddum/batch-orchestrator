-- BatchForge initial schema.
-- PostgreSQL is the single source of truth for job/task state, ownership (leases) and budget.

CREATE TABLE jobs (
    id                 UUID PRIMARY KEY,
    name               VARCHAR(255),
    model              VARCHAR(100)  NOT NULL,
    prompt_template    TEXT          NOT NULL,
    status             VARCHAR(30)   NOT NULL DEFAULT 'QUEUED',
    total_tasks        INT           NOT NULL DEFAULT 0,
    completed_tasks    INT           NOT NULL DEFAULT 0,
    failed_tasks       INT           NOT NULL DEFAULT 0,
    max_budget_usd     NUMERIC(12,6) NOT NULL,
    reserved_cost_usd  NUMERIC(12,6) NOT NULL DEFAULT 0,
    actual_spend_usd   NUMERIC(12,6) NOT NULL DEFAULT 0,
    max_concurrency    INT           NOT NULL DEFAULT 5,
    max_attempts       INT           NOT NULL DEFAULT 3,
    max_output_tokens  INT           NOT NULL DEFAULT 256,
    temperature        NUMERIC(4,2)  NOT NULL DEFAULT 0,
    cache_enabled      BOOLEAN       NOT NULL DEFAULT TRUE,
    created_at         TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMPTZ   NOT NULL DEFAULT NOW(),

    CHECK (status IN ('QUEUED','RUNNING','PAUSED','PAUSED_BUDGET','COMPLETED','COMPLETED_WITH_ERRORS','FAILED')),
    CHECK (max_budget_usd >= 0),
    CHECK (max_concurrency > 0),
    CHECK (max_attempts > 0),
    CHECK (max_output_tokens > 0),
    CHECK (reserved_cost_usd >= 0),
    CHECK (actual_spend_usd >= 0)
);

CREATE TABLE tasks (
    id                  UUID PRIMARY KEY,
    job_id              UUID          NOT NULL REFERENCES jobs(id) ON DELETE CASCADE,
    line_no             INT           NOT NULL,
    input_data          JSONB         NOT NULL,
    prompt              TEXT          NOT NULL,
    idempotency_key     VARCHAR(64)   NOT NULL,
    status              VARCHAR(30)   NOT NULL DEFAULT 'PENDING',
    attempt_count       INT           NOT NULL DEFAULT 0,
    max_attempts        INT           NOT NULL DEFAULT 3,
    -- Lease / fencing. lease_version increases on every claim and is the fencing token:
    -- heartbeats and completions must match (lease_owner, lease_version) to take effect.
    lease_owner         VARCHAR(255),
    lease_version       BIGINT        NOT NULL DEFAULT 0,
    lease_expires_at    TIMESTAMPTZ,
    heartbeat_at        TIMESTAMPTZ,
    next_attempt_at     TIMESTAMPTZ,
    estimated_cost_usd  NUMERIC(12,6) NOT NULL DEFAULT 0,
    -- Budget currently reserved on behalf of this task's in-flight attempt.
    -- Released exactly once by whichever path (completion / failure / reaper) wins the row lock.
    reserved_cost_usd   NUMERIC(12,6) NOT NULL DEFAULT 0,
    provider_request_id VARCHAR(255),
    last_error          TEXT,
    created_at          TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ   NOT NULL DEFAULT NOW(),

    UNIQUE (job_id, idempotency_key),
    CHECK (status IN ('PENDING','RUNNING','RETRY_WAIT','SUCCEEDED','DEAD_LETTER')),
    CHECK (attempt_count >= 0),
    CHECK (max_attempts > 0),
    CHECK (reserved_cost_usd >= 0),
    CHECK (status = 'RUNNING' OR reserved_cost_usd = 0)
);

CREATE TABLE task_results (
    task_id             UUID PRIMARY KEY REFERENCES tasks(id) ON DELETE CASCADE,
    result              JSONB         NOT NULL,
    input_tokens        INT           NOT NULL DEFAULT 0,
    output_tokens       INT           NOT NULL DEFAULT 0,
    actual_cost_usd     NUMERIC(12,6) NOT NULL DEFAULT 0,
    provider_request_id VARCHAR(255),
    from_cache          BOOLEAN       NOT NULL DEFAULT FALSE,
    completed_at        TIMESTAMPTZ   NOT NULL DEFAULT NOW()
);

CREATE TABLE result_cache (
    idempotency_key VARCHAR(64) PRIMARY KEY,
    result          JSONB         NOT NULL,
    input_tokens    INT           NOT NULL DEFAULT 0,
    output_tokens   INT           NOT NULL DEFAULT 0,
    actual_cost_usd NUMERIC(12,6) NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ   NOT NULL DEFAULT NOW()
);

-- One row per execution attempt. Feeds metrics (latency percentiles, 429 counts, retries).
CREATE TABLE task_attempts (
    id            BIGSERIAL PRIMARY KEY,
    task_id       UUID         NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
    job_id        UUID         NOT NULL REFERENCES jobs(id) ON DELETE CASCADE,
    attempt_no    INT          NOT NULL,
    lease_version BIGINT       NOT NULL,
    worker_id     VARCHAR(255) NOT NULL,
    outcome       VARCHAR(30)  NOT NULL DEFAULT 'IN_PROGRESS',
    http_status   INT,
    latency_ms    BIGINT,
    error         TEXT,
    started_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    finished_at   TIMESTAMPTZ,

    UNIQUE (task_id, lease_version)
);

CREATE INDEX idx_tasks_pending  ON tasks(status, next_attempt_at, created_at, line_no);
CREATE INDEX idx_tasks_lease    ON tasks(status, lease_expires_at);
CREATE INDEX idx_tasks_job      ON tasks(job_id, status);
CREATE INDEX idx_jobs_status    ON jobs(status);
CREATE INDEX idx_attempts_job   ON task_attempts(job_id, started_at);
