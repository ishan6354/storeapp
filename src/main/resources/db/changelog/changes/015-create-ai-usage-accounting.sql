-- ============================================================
-- AI USAGE ACCOUNTING
-- ============================================================
--
-- Tracks token budgets, provider-call reservations and
-- actual AI provider consumption.
--
-- Redis:
--   Atomic token bucket enforcement.
--
-- PostgreSQL:
--   Durable budget configuration and usage history.
--
-- A single AI job can produce multiple provider calls.
-- Every actual provider-call attempt has its own reservation.
-- ============================================================


-- ============================================================
-- 1. AI USAGE BUDGETS
-- ============================================================

CREATE TABLE ai_usage_budgets
(
    id UUID PRIMARY KEY,

    -- GLOBAL applies across users.
    -- USER applies to one StoreApp account.
    scope_type VARCHAR(10) NOT NULL
        CHECK (scope_type IN ('GLOBAL', 'USER')),

    owner_id UUID
        REFERENCES users(id)
            ON DELETE RESTRICT,

    -- Examples: OPENAI.
    provider VARCHAR(40) NOT NULL,

    -- Separate embedding and LLM token budgets.
    usage_family VARCHAR(20) NOT NULL
        CHECK (usage_family IN ('EMBEDDING', 'LLM')),

    -- Maximum tokens accumulated in the bucket.
    capacity_tokens BIGINT NOT NULL
        CHECK (capacity_tokens > 0),

    -- Refill rate measured in tokens per second.
    -- Zero means no automatic refill.
    refill_tokens_per_second NUMERIC(20, 6) NOT NULL
        CHECK (refill_tokens_per_second >= 0),

    enabled BOOLEAN NOT NULL DEFAULT TRUE,

    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    CONSTRAINT chk_ai_usage_budget_scope_owner
        CHECK (
            (
                scope_type = 'GLOBAL'
                AND owner_id IS NULL
            )
            OR
            (
                scope_type = 'USER'
                AND owner_id IS NOT NULL
            )
        )
);


-- Only one global budget per provider and usage family.
CREATE UNIQUE INDEX uq_ai_usage_budget_global
    ON ai_usage_budgets(provider, usage_family)
    WHERE scope_type = 'GLOBAL';


-- Only one budget per user, provider and usage family.
CREATE UNIQUE INDEX uq_ai_usage_budget_user
    ON ai_usage_budgets(
        owner_id,
        provider,
        usage_family
    )
    WHERE scope_type = 'USER';


-- ============================================================
-- 2. AI USAGE RESERVATIONS
-- ============================================================

CREATE TABLE ai_usage_reservations
(
    id UUID PRIMARY KEY,

    -- Stable identifier for one physical provider-call attempt.
    -- Re-delivery of the same attempt must reuse this key.
    idempotency_key UUID NOT NULL UNIQUE,

    -- Groups provider calls belonging to one logical operation.
    operation_id UUID NOT NULL,

    operation_type VARCHAR(32) NOT NULL
        CHECK (
            operation_type IN (
                'DOCUMENT_INDEXING',
                'IMAGE_INDEXING',
                'IMAGE_SEARCH',
                'DOCUMENT_RETRIEVAL',
                'RAG_ANSWER'
            )
        ),

    owner_id UUID NOT NULL
        REFERENCES users(id)
            ON DELETE RESTRICT,

    ai_job_id UUID
        REFERENCES ai_jobs(id)
            ON DELETE RESTRICT,

    index_version_id UUID
        REFERENCES document_index_versions(id)
            ON DELETE RESTRICT,

    provider VARCHAR(40) NOT NULL,

    model VARCHAR(100) NOT NULL,

    usage_family VARCHAR(20) NOT NULL
        CHECK (usage_family IN ('EMBEDDING', 'LLM')),

    -- Job attempt and provider attempt are different concepts.
    job_attempt_number INTEGER
        CHECK (
            job_attempt_number IS NULL
            OR job_attempt_number > 0
        ),

    provider_attempt_number INTEGER NOT NULL DEFAULT 1
        CHECK (provider_attempt_number > 0),

    -- Maximum usage reserved before calling the provider.
    reserved_tokens BIGINT NOT NULL
        CHECK (reserved_tokens > 0),

    -- Actual usage is populated after successful reconciliation.
    actual_input_tokens BIGINT,
    actual_output_tokens BIGINT,
    actual_total_tokens BIGINT,

    status VARCHAR(20) NOT NULL
        CHECK (
            status IN (
                'RESERVED',
                'SETTLED',
                'UNCERTAIN',
                'RELEASED'
            )
        ),

    -- Expired reservations are examined by the recovery process.
    expires_at TIMESTAMPTZ NOT NULL,

    provider_request_id VARCHAR(255),

    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    settled_at TIMESTAMPTZ,

    uncertain_at TIMESTAMPTZ,

    released_at TIMESTAMPTZ,

    CONSTRAINT chk_ai_usage_reservation_job_attempt
        CHECK (
            (
                ai_job_id IS NULL
                AND job_attempt_number IS NULL
            )
            OR
            (
                ai_job_id IS NOT NULL
                AND job_attempt_number IS NOT NULL
            )
        ),

    CONSTRAINT chk_ai_usage_reservation_actual_tokens
        CHECK (
            (
                actual_input_tokens IS NULL
                AND actual_output_tokens IS NULL
                AND actual_total_tokens IS NULL
            )
            OR
            (
                actual_input_tokens IS NOT NULL
                AND actual_output_tokens IS NOT NULL
                AND actual_total_tokens IS NOT NULL
                AND actual_input_tokens >= 0
                AND actual_output_tokens >= 0
                AND actual_total_tokens > 0
                AND actual_total_tokens =
                    actual_input_tokens + actual_output_tokens
            )
        ),

    CONSTRAINT chk_ai_usage_reservation_lifecycle
        CHECK (
            (
                status = 'RESERVED'
                AND actual_total_tokens IS NULL
                AND settled_at IS NULL
                AND uncertain_at IS NULL
                AND released_at IS NULL
            )
            OR
            (
                status = 'SETTLED'
                AND actual_total_tokens IS NOT NULL
                AND settled_at IS NOT NULL
                AND uncertain_at IS NULL
                AND released_at IS NULL
            )
            OR
            (
                status = 'UNCERTAIN'
                AND actual_total_tokens IS NULL
                AND settled_at IS NULL
                AND uncertain_at IS NOT NULL
                AND released_at IS NULL
            )
            OR
            (
                status = 'RELEASED'
                AND actual_total_tokens IS NULL
                AND settled_at IS NULL
                AND uncertain_at IS NULL
                AND released_at IS NOT NULL
            )
        )
);


-- Retrieve reservations for a particular user.
CREATE INDEX idx_ai_usage_reservations_owner_created
    ON ai_usage_reservations(owner_id, created_at DESC);


-- Retrieve reservations belonging to an AI job.
CREATE INDEX idx_ai_usage_reservations_job
    ON ai_usage_reservations(ai_job_id)
    WHERE ai_job_id IS NOT NULL;


-- Find reservations requiring expiration and recovery handling.
CREATE INDEX idx_ai_usage_reservations_recovery
    ON ai_usage_reservations(expires_at)
    WHERE status = 'RESERVED';


-- Retrieve provider calls belonging to one operation.
CREATE INDEX idx_ai_usage_reservations_operation
    ON ai_usage_reservations(operation_id, created_at);


-- ============================================================
-- 3. AI USAGE EVENTS
-- ============================================================

CREATE TABLE ai_usage_events
(
    -- Generated once for one settled provider-call event.
    id UUID PRIMARY KEY,

    -- One settled event per provider-call reservation.
    reservation_id UUID NOT NULL UNIQUE
        REFERENCES ai_usage_reservations(id)
            ON DELETE RESTRICT,

    owner_id UUID NOT NULL
        REFERENCES users(id)
            ON DELETE RESTRICT,

    ai_job_id UUID
        REFERENCES ai_jobs(id)
            ON DELETE RESTRICT,

    index_version_id UUID
        REFERENCES document_index_versions(id)
            ON DELETE RESTRICT,

    operation_id UUID NOT NULL,

    operation_type VARCHAR(32) NOT NULL
        CHECK (
            operation_type IN (
                'DOCUMENT_INDEXING',
                'IMAGE_INDEXING',
                'IMAGE_SEARCH',
                'DOCUMENT_RETRIEVAL',
                'RAG_ANSWER'
            )
        ),

    provider VARCHAR(40) NOT NULL,

    model VARCHAR(100) NOT NULL,

    usage_family VARCHAR(20) NOT NULL
        CHECK (usage_family IN ('EMBEDDING', 'LLM')),

    input_tokens BIGINT NOT NULL
        CHECK (input_tokens >= 0),

    output_tokens BIGINT NOT NULL
        CHECK (output_tokens >= 0),

    total_tokens BIGINT NOT NULL
        CHECK (
            total_tokens > 0
            AND total_tokens = input_tokens + output_tokens
        ),

    provider_request_id VARCHAR(255),

    occurred_at TIMESTAMPTZ NOT NULL,

    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);


-- User usage history.
CREATE INDEX idx_ai_usage_events_owner_occurred
    ON ai_usage_events(owner_id, occurred_at DESC);


-- Usage associated with AI jobs.
CREATE INDEX idx_ai_usage_events_job
    ON ai_usage_events(ai_job_id)
    WHERE ai_job_id IS NOT NULL;


-- Usage associated with one logical operation.
CREATE INDEX idx_ai_usage_events_operation
    ON ai_usage_events(operation_id, occurred_at);


-- ============================================================
-- END OF MIGRATION
-- ============================================================