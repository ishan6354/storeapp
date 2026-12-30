-- ============================================================
-- ALLOW INTERNAL IMAGE INDEXING JOBS
-- ============================================================
--
-- IMAGE_INDEXING was added to the Java AiJobType enum,
-- but was missing from the original PostgreSQL constraint.
--
-- This migration synchronizes the database constraint
-- with the application's supported AI job types.
-- ============================================================

ALTER TABLE ai_jobs
    DROP CONSTRAINT ai_jobs_job_type_check;

ALTER TABLE ai_jobs
    ADD CONSTRAINT ai_jobs_job_type_check
        CHECK (
            job_type IN (
                'IMAGE_ANALYSIS',
                'IMAGE_INDEXING',
                'DOCUMENT_INDEXING',
                'RAG_QUESTION',
                'IMAGE_GENERATION'
            )
        );