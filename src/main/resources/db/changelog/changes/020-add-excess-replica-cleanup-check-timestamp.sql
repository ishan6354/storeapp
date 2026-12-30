-- Record when excess-replica cleanup last examined a logical chunk.
--
-- NULL means the chunk has not yet been examined.

ALTER TABLE object_chunks
    ADD COLUMN last_excess_replica_cleanup_checked_at TIMESTAMPTZ;