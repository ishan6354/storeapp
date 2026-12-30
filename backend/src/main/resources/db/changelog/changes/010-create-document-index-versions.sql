-- ============================================================
-- DOCUMENT INDEX VERSIONS
-- ============================================================
-- Maintains the indexing lifecycle of StoreApp objects.
--
-- PostgreSQL is the authoritative source for determining
-- which document versions are searchable.
--
-- Qdrant stores vectors but does not decide publication.
-- ============================================================

CREATE TABLE document_index_versions
(
    -- Unique identifier for this indexed document version.
    id UUID PRIMARY KEY,

    -- Owner of the original StoreApp object.
    owner_id UUID NOT NULL
        REFERENCES users(id)
            ON DELETE RESTRICT,

    -- Original StoreApp object.
    --
    -- RESTRICT ensures indexing metadata cannot disappear
    -- before the deletion workflow cleans up its vectors.
    object_id UUID NOT NULL
        REFERENCES objects(id)
            ON DELETE RESTRICT,

    -- AI job responsible for indexing this document.
    ai_job_id UUID NOT NULL UNIQUE
        REFERENCES ai_jobs(id)
            ON DELETE RESTRICT,

    -- SHA-256 checksum of the original document.
    document_checksum VARCHAR(64) NOT NULL
        CHECK (
            document_checksum ~ '^[0-9a-f]{64}$'
),

    -- DOCUMENT or IMAGE.
    source_type VARCHAR(20) NOT NULL
        CHECK (
            source_type IN ('DOCUMENT', 'IMAGE')
        ),

    -- Current indexing lifecycle state.
    status VARCHAR(20) NOT NULL DEFAULT 'INDEXING'
        CHECK (
            status IN (
                'INDEXING',
                'PUBLISHED',
                'SUPERSEDED',
                'FAILED'
            )
        ),

    -- Number of chunks successfully stored for this version.
    chunk_count INTEGER NOT NULL DEFAULT 0
        CHECK (chunk_count >= 0),

    -- Sanitized failure information.
    failure_code VARCHAR(100),

    failure_message VARCHAR(1000),

    -- Lifecycle timestamps.
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    published_at TIMESTAMPTZ,

    -- JPA optimistic locking.
    version BIGINT NOT NULL DEFAULT 0,

    -- Published and superseded versions must have a publication
    -- timestamp and at least one successfully indexed chunk.
    --
    -- INDEXING and FAILED versions must not have a publication
    -- timestamp.
    CONSTRAINT chk_document_index_publication
        CHECK (
            (
                status IN ('PUBLISHED', 'SUPERSEDED')
                AND published_at IS NOT NULL
                AND chunk_count > 0
            )
            OR
            (
                status IN ('INDEXING', 'FAILED')
                AND published_at IS NULL
            )
        )
);


-- ============================================================
-- INDEXES
-- ============================================================

-- A StoreApp object can have only one published version
-- for each source type.
--
-- Partial uniqueness allows indexing and failed versions
-- to coexist with the currently published version.
CREATE UNIQUE INDEX idx_document_index_one_published_version
    ON document_index_versions(
                               owner_id,
                               object_id,
                               source_type
        )
    WHERE status = 'PUBLISHED';


-- Retrieve versions belonging to an object.
CREATE INDEX idx_document_index_object_status
    ON document_index_versions(
                               owner_id,
                               object_id,
                               source_type,
                               status
        );


-- Find indexing jobs that require recovery or inspection.
CREATE INDEX idx_document_index_status_updated
    ON document_index_versions(
                               status,
                               updated_at
        )
    WHERE status IN ('INDEXING', 'FAILED');