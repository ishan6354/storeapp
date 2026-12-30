-- ============================================================
-- AI JOB LEASES
-- ============================================================
-- Provides renewable ownership leases for running AI jobs.
--
-- A worker receives a unique lease token when it claims a job.
--
-- The worker periodically renews lease_expires_at while
-- processing the AI request.
--
-- If the lease expires, another worker can safely recover it.
-- ============================================================


-- Unique token identifying the current worker.
ALTER TABLE ai_jobs
    ADD COLUMN lease_token UUID;


-- Expiration timestamp of the current worker lease.
ALTER TABLE ai_jobs
    ADD COLUMN lease_expires_at TIMESTAMPTZ;


-- Both lease fields must either be present or be NULL.
ALTER TABLE ai_jobs
    ADD CONSTRAINT chk_ai_jobs_lease_pair
        CHECK (
            (lease_token IS NULL) = (lease_expires_at IS NULL)
            );


-- Efficiently find running jobs with expired leases.
CREATE INDEX idx_ai_jobs_expired_leases
    ON ai_jobs(lease_expires_at)
    WHERE status = 'RUNNING';