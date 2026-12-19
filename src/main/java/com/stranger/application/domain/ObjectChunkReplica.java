package com.stranger.application.domain;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Getter
@Entity
@Table(name = "object_chunk_replicas")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ObjectChunkReplica {

    @EmbeddedId
    private ObjectChunkReplicaId id;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private ChunkReplicaStatus status;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;


    public ObjectChunkReplica(
            UUID objectId,
            int chunkNumber,
            String nodeId
    ) {
        this.id = new ObjectChunkReplicaId(
                objectId,
                chunkNumber,
                nodeId
        );

        // Initially, the replica has not been confirmed by the node.
        this.status = ChunkReplicaStatus.PENDING;
    }

    @PrePersist
    protected void onCreate() {
        Instant now = Instant.now();

        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = Instant.now();
    }

    public void markAvailable() {
        this.status = ChunkReplicaStatus.AVAILABLE;
    }

    public void markFailed() {
        this.status = ChunkReplicaStatus.FAILED;
    }
    // Mark the replica as pending when a new storage attempt begins.
    public void markPending() {
        this.status = ChunkReplicaStatus.PENDING;
    }

}
