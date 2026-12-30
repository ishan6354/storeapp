-- ============================================================
-- QDRANT CLEANUP TRACKING
-- ============================================================
-- Tracks cleanup of superseded and failed document versions.
--
-- PostgreSQL is the source of truth for cleanup progress.
-- Qdrant operations happen outside database transactions.
--
-- Cleanup can be safely retried after application restarts.
-- ============================================================

ALTER TABLE document_index_versions

    ADD COLUMN qdrant_cleanup_status VARCHAR(20)
        NOT NULL DEFAULT 'NOT_REQUIRED',

    ADD COLUMN qdrant_cleanup_attempt_count INTEGER
        NOT NULL DEFAULT 0,

    ADD COLUMN qdrant_cleanup_next_attempt_at TIMESTAMPTZ
        NOT NULL DEFAULT CURRENT_TIMESTAMP,

    ADD COLUMN qdrant_cleanup_last_attempt_at TIMESTAMPTZ,

    ADD COLUMN qdrant_cleanup_lease_token UUID,

    ADD COLUMN qdrant_cleanup_lease_until TIMESTAMPTZ,

    ADD COLUMN qdrant_cleanup_error VARCHAR(1000);


-- ============================================================
-- CLEANUP STATUS VALIDATION
-- ============================================================

ALTER TABLE document_index_versions

    ADD CONSTRAINT chk_document_index_qdrant_cleanup_status

        CHECK (
            qdrant_cleanup_status IN (
                                      'NOT_REQUIRED',
                                      'PENDING',
                                      'IN_PROGRESS',
                                      'COMPLETED'
                )
            );


-- ============================================================
-- CLEANUP ATTEMPT VALIDATION
-- ============================================================

ALTER TABLE document_index_versions

    ADD CONSTRAINT chk_document_index_cleanup_attempt_count

        CHECK (
            qdrant_cleanup_attempt_count >= 0
            );


-- ============================================================
-- CLEANUP LEASE VALIDATION
-- ============================================================

-- IN_PROGRESS must have both lease fields.
-- Every other state must have neither field.

ALTER TABLE document_index_versions

    ADD CONSTRAINT chk_document_index_cleanup_lease_pair

        CHECK (
            (
                qdrant_cleanup_status = 'IN_PROGRESS'
                    AND qdrant_cleanup_lease_token IS NOT NULL
                    AND qdrant_cleanup_lease_until IS NOT NULL
                )
                OR
            (
                qdrant_cleanup_status <> 'IN_PROGRESS'
                    AND qdrant_cleanup_lease_token IS NULL
                    AND qdrant_cleanup_lease_until IS NULL
                )
            );


-- ============================================================
-- CLEANUP WORKER INDEX
-- ============================================================

CREATE INDEX idx_document_index_qdrant_cleanup

    ON document_index_versions(
                               qdrant_cleanup_status,
                               qdrant_cleanup_next_attempt_at,
                               updated_at
        )

    WHERE qdrant_cleanup_status IN (
        'PENDING',
        'IN_PROGRESS'
    );