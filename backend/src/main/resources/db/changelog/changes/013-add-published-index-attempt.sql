-- ============================================================
-- PUBLISHED INDEXING ATTEMPT
-- ============================================================
--
-- Records which AI-job attempt successfully produced the
-- searchable Qdrant vectors for a document index version.
--
-- PostgreSQL remains the authority for publication.
--
-- Existing PUBLISHED and SUPERSEDED versions are backfilled
-- from their associated AI job attempt counters.
-- ============================================================

ALTER TABLE document_index_versions
    ADD COLUMN published_attempt_number INTEGER;


-- ============================================================
-- BACKFILL EXISTING PUBLISHED VERSIONS
-- ============================================================

UPDATE document_index_versions AS index_version
SET published_attempt_number = ai_job.attempt_count
FROM ai_jobs AS ai_job
WHERE ai_job.id = index_version.ai_job_id
  AND index_version.status IN ('PUBLISHED', 'SUPERSEDED');


-- ============================================================
-- PUBLISHED ATTEMPT VALIDATION
-- ============================================================

ALTER TABLE document_index_versions
    ADD CONSTRAINT chk_document_index_published_attempt
        CHECK (
            (
                status IN ('PUBLISHED', 'SUPERSEDED')
                AND published_attempt_number IS NOT NULL
                AND published_attempt_number > 0
            )
            OR
            (
                status IN ('INDEXING', 'FAILED')
                AND published_attempt_number IS NULL
            )
        );