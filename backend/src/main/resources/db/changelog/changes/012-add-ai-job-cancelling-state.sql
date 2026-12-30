-- ============================================================
-- ADD COOPERATIVE AI JOB CANCELLATION STATE
-- ============================================================
--
-- RUNNING jobs can transition to CANCELLING.
-- The worker retains its lease until it acknowledges cancellation.
--
-- ============================================================

ALTER TABLE ai_jobs
DROP CONSTRAINT IF EXISTS ai_jobs_status_check;

ALTER TABLE ai_jobs
    ADD CONSTRAINT chk_ai_jobs_status
        CHECK (
            status IN (
                       'QUEUED',
                       'RUNNING',
                       'CANCELLING',
                       'COMPLETED',
                       'FAILED',
                       'CANCELLED'
                )
            );