-- ============================================================
-- UPLOAD COMPLETION LEASE FENCING
-- ============================================================
-- Each completion attempt receives a unique ownership token.
--
-- The token prevents an expired completion worker from modifying
-- metadata belonging to a newer completion attempt.
-- ============================================================


-- Add the unique ownership token.
ALTER TABLE upload_sessions
    ADD COLUMN completion_lease_token UUID;


-- Existing COMPLETING sessions were created without ownership tokens.
--
-- Their workers cannot safely retain ownership after this migration.
-- Return those sessions to IN_PROGRESS so they can be retried.
--
-- Uploaded parts and distributed chunk metadata are preserved.
UPDATE upload_sessions
SET status = 'IN_PROGRESS',
    completion_lease_until = NULL
WHERE status = 'COMPLETING';


-- Normalize any stale lease timestamps on other session states.
UPDATE upload_sessions
SET completion_lease_until = NULL
WHERE status <> 'COMPLETING';


-- Enforce the lease invariant:
--
-- COMPLETING:
--   token and expiration must both exist.
--
-- Every other state:
--   token and expiration must both be NULL.
ALTER TABLE upload_sessions
    ADD CONSTRAINT chk_upload_sessions_completion_lease_pair
        CHECK (
            (
                status = 'COMPLETING'
                    AND completion_lease_token IS NOT NULL
                    AND completion_lease_until IS NOT NULL
                )
                OR
            (
                status <> 'COMPLETING'
                    AND completion_lease_token IS NULL
                    AND completion_lease_until IS NULL
                )
            );