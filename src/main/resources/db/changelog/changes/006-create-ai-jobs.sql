-- ============================================================
-- AI JOBS
-- ============================================================
-- Stores durable AI processing requests.
--
-- Supported operations:
-- IMAGE_ANALYSIS
-- DOCUMENT_INDEXING
-- RAG_QUESTION
-- IMAGE_GENERATION
--
-- PostgreSQL is the source of truth.
-- Redis is only used for notifications.
-- ============================================================

CREATE TABLE ai_jobs
(
    -- Unique identifier for each AI job.
    id UUID PRIMARY KEY,

    -- User who requested the AI operation.
    owner_id UUID NOT NULL
        REFERENCES users(id)
            ON DELETE RESTRICT,

    -- Type of AI operation.
    job_type VARCHAR(40) NOT NULL
        CHECK (
            job_type IN (
                         'IMAGE_ANALYSIS',
                         'DOCUMENT_INDEXING',
                         'RAG_QUESTION',
                         'IMAGE_GENERATION'
                )
            ),

    -- Current lifecycle status.
    status VARCHAR(20) NOT NULL DEFAULT 'QUEUED'
        CHECK (
            status IN (
                       'QUEUED',
                       'RUNNING',
                       'COMPLETED',
                       'FAILED',
                       'CANCELLED'
                )
            ),

    -- StoreApp input and output object identifiers.
    --
    -- These are UUID references rather than foreign keys.
    -- This preserves job history if an associated object is deleted.
    -- The application must still validate ownership and object existence.

    input_object_id UUID,

    output_object_id UUID,

    -- Serialized AI request parameters.
    request_payload TEXT NOT NULL DEFAULT '{}',

    -- Processing progress between 0 and 100.
    progress_percent SMALLINT NOT NULL DEFAULT 0
        CHECK (progress_percent BETWEEN 0 AND 100),

    -- Human-readable processing information.
    status_message VARCHAR(500),

    -- Sanitized failure information.
    error_code VARCHAR(100),
    error_message VARCHAR(1000),

    -- Retry configuration.
    attempt_count INTEGER NOT NULL DEFAULT 0
        CHECK (attempt_count >= 0),

    max_attempts INTEGER NOT NULL DEFAULT 3
        CHECK (max_attempts > 0),

    CONSTRAINT chk_ai_jobs_attempts
        CHECK (attempt_count <= max_attempts),

    -- Earliest time when a worker can claim the job.
    available_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    -- Lifecycle timestamps.
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    started_at TIMESTAMPTZ,

    completed_at TIMESTAMPTZ,

    cancelled_at TIMESTAMPTZ,

    -- Stores the result returned by the AI model.
    result_payload TEXT,

    -- Optimistic locking.
    version BIGINT NOT NULL DEFAULT 0

);


-- ============================================================
-- INDEXES
-- ============================================================

-- Retrieve jobs belonging to a particular user.
CREATE INDEX idx_ai_jobs_owner_created
    ON ai_jobs(owner_id, created_at DESC);


-- Find jobs waiting to be processed.
CREATE INDEX idx_ai_jobs_claimable
    ON ai_jobs(available_at, created_at)
    WHERE status = 'QUEUED';


-- Retrieve jobs by type and status.
CREATE INDEX idx_ai_jobs_type_status
    ON ai_jobs(job_type, status);