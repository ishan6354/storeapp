-- ============================================================
-- AI IMAGE GENERATION PREVIEWS
-- ============================================================
--
-- Generated images remain temporary until explicitly saved.
--
-- target_object_id is allocated when the preview is created.
-- This provides a stable destination when Save is retried after
-- a coordinator failure.
--
-- Saved objects retain source_preview_id as an idempotency key.
-- ============================================================

CREATE TABLE ai_image_previews
(
    id UUID PRIMARY KEY,

    owner_id UUID NOT NULL
        REFERENCES users(id)
            ON DELETE RESTRICT,

    ai_job_id UUID NOT NULL UNIQUE
        REFERENCES ai_jobs(id)
            ON DELETE RESTRICT,

    -- Permanent object ID reserved for an eventual Save.
    -- No objects row exists until the user saves the preview.
    target_object_id UUID NOT NULL UNIQUE,

    content_type VARCHAR(255) NOT NULL
        CHECK (content_type = 'image/png'),

    size_bytes BIGINT NOT NULL
        CHECK (size_bytes > 0),

    checksum_sha256 VARCHAR(64) NOT NULL
        CHECK (checksum_sha256 ~ '^[0-9a-f]{64}$'),

    width INTEGER NOT NULL
        CHECK (width > 0),

    height INTEGER NOT NULL
        CHECK (height > 0),

    generation_seed BIGINT
        CHECK (
            generation_seed IS NULL
            OR generation_seed >= 0
        ),

    generation_duration_ms BIGINT NOT NULL
        CHECK (generation_duration_ms >= 0),

    status VARCHAR(16) NOT NULL DEFAULT 'READY'
        CHECK (
            status IN (
                'READY',
                'SAVED',
                'DISCARDED',
                'EXPIRED'
            )
        ),

    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    expires_at TIMESTAMPTZ NOT NULL,

    saved_at TIMESTAMPTZ,

    discarded_at TIMESTAMPTZ,

    expired_at TIMESTAMPTZ,

    CONSTRAINT chk_ai_image_preview_expiration
        CHECK (expires_at > created_at),

    CONSTRAINT chk_ai_image_preview_lifecycle
        CHECK (
            (
                status = 'READY'
                AND saved_at IS NULL
                AND discarded_at IS NULL
                AND expired_at IS NULL
            )
            OR
            (
                status = 'SAVED'
                AND saved_at IS NOT NULL
                AND discarded_at IS NULL
                AND expired_at IS NULL
            )
            OR
            (
                status = 'DISCARDED'
                AND saved_at IS NULL
                AND discarded_at IS NOT NULL
                AND expired_at IS NULL
            )
            OR
            (
                status = 'EXPIRED'
                AND saved_at IS NULL
                AND discarded_at IS NULL
                AND expired_at IS NOT NULL
            )
        )
);


-- Retrieve previews belonging to one user.
CREATE INDEX idx_ai_image_previews_owner_created
    ON ai_image_previews(owner_id, created_at DESC);


-- Find previews requiring expiration cleanup.
CREATE INDEX idx_ai_image_previews_expiration
    ON ai_image_previews(expires_at, id)
    WHERE status = 'READY';


-- A permanent object can originate from at most one preview.
ALTER TABLE objects
    ADD COLUMN source_preview_id UUID;

ALTER TABLE objects
    ADD CONSTRAINT fk_objects_source_preview
        FOREIGN KEY (source_preview_id)
            REFERENCES ai_image_previews(id)
                ON DELETE RESTRICT;

CREATE UNIQUE INDEX uq_objects_source_preview_id
    ON objects(source_preview_id)
    WHERE source_preview_id IS NOT NULL;


-- ============================================================
-- END OF MIGRATION
-- ============================================================