-- Record when a logical chunk was last examined by the repair worker.
ALTER TABLE object_chunks
    ADD COLUMN last_repair_checked_at TIMESTAMPTZ;