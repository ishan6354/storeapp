-- Track successful deletion of temporary preview files.
--
-- NULL means filesystem cleanup is still pending.
-- A timestamp means the corresponding PNG was deleted.

ALTER TABLE ai_image_previews
    ADD COLUMN file_deleted_at TIMESTAMPTZ;

-- Efficiently retrieve terminal previews awaiting file cleanup.
CREATE INDEX idx_ai_image_previews_pending_file_cleanup
    ON ai_image_previews(status, created_at, id)
    WHERE status IN ('SAVED', 'DISCARDED', 'EXPIRED')
      AND file_deleted_at IS NULL;