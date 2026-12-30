package com.stranger.application.domain;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Getter
@Entity
@Table(name = "object_chunks")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ObjectChunk {

    @EmbeddedId
    private ObjectChunkId id;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    @Column(name = "checksum_sha256", nullable = false, length = 64)
    private String checksumSha256;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    // Last time a repair worker examined this logical chunk.
    // This is separate from createdAt, which must never change.
    @Column(name = "last_repair_checked_at")
    private Instant lastRepairCheckedAt;

    // Last time excess-replica cleanup examined this logical chunk.
    // Kept separate from repair scheduling.
    @Column(name = "last_excess_replica_cleanup_checked_at")
    private Instant lastExcessReplicaCleanupCheckedAt;

    public ObjectChunk(
            UUID objectId,
            int chunkNumber,
            long sizeBytes,
            String checksumSha256
    ) {
        this.id = new ObjectChunkId(objectId, chunkNumber);
        this.sizeBytes = sizeBytes;
        this.checksumSha256 = checksumSha256;
    }

    // Set the creation timestamp before the entity is persisted.
    @PrePersist
    protected void onCreate() {
        this.createdAt = Instant.now();
    }

}
