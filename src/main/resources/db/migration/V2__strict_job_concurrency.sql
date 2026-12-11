-- Strict per-job concurrency.
-- V1 enforced max_concurrency with a COUNT(*) subquery in the claim query. Concurrent claimers could all see
-- the same count before any of them committed, so a job could overshoot its limit (observed: 10 running, limit 8).
-- running_tasks is now taken and released in the same conditional UPDATE that reserves/settles the budget, so the
-- check and the increment are atomic under the job row lock.

ALTER TABLE jobs ADD COLUMN running_tasks INT NOT NULL DEFAULT 0;

UPDATE jobs j
SET running_tasks = (SELECT count(*) FROM tasks t WHERE t.job_id = j.id AND t.status = 'RUNNING');

ALTER TABLE jobs ADD CONSTRAINT jobs_running_tasks_nonnegative CHECK (running_tasks >= 0);
