package com.stranger.application.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.util.Objects;
import java.util.UUID;

@Getter
@Embeddable
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ObjectChunkReplicaId implements Serializable {

    @Column(name = "object_id", nullable = false)
    private UUID objectId;

    @Column(name = "chunk_number", nullable = false)
    private int chunkNumber;

    @Column(name = "node_id", nullable = false)
    private String nodeId;

    public ObjectChunkReplicaId(
            UUID objectId,
            int chunkNumber,
            String nodeId
    ) {
        this.objectId = objectId;
        this.chunkNumber = chunkNumber;
        this.nodeId = nodeId;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }

        if (!(object instanceof ObjectChunkReplicaId that)) {
            return false;
        }

        return chunkNumber == that.chunkNumber
                && Objects.equals(objectId, that.objectId)
                && Objects.equals(nodeId, that.nodeId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(objectId, chunkNumber, nodeId);
    }
}
