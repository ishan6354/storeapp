package com.stranger.application.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.util.Objects;
import java.util.UUID;

@Embeddable
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Getter
@AllArgsConstructor
public class ObjectChunkId implements Serializable {

    @Column(name = "object_id", nullable = false)
    private UUID objectId;

    @Column(name = "chunk_number", nullable = false)
    private int chunkNumber;

    // Composite IDs must compare both fields.
    @Override
    public boolean equals(Object object) {
        if (this == object) {
            return true;
        }

        if (!(object instanceof ObjectChunkId that)) {
            return false;
        }

        return chunkNumber == that.chunkNumber
                && Objects.equals(objectId, that.objectId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(objectId, chunkNumber);
    }
}