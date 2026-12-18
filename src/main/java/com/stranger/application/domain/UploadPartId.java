package com.stranger.application.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.io.Serial;
import java.io.Serializable;
import java.util.Objects;
import java.util.UUID;

@Getter
@Embeddable
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class UploadPartId implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @Column(name = "upload_id", nullable = false)
    private UUID uploadId;

    @Column(name = "part_number", nullable = false)
    private int partNumber;

    public UploadPartId(UUID uploadId, int partNumber) {
        this.uploadId = uploadId;
        this.partNumber = partNumber;
    }


    // Two IDs are equal when both their fields match.
    @Override
    public boolean equals(Object object) {

        if (this == object) {
            return true;
        }

        if (object == null || getClass() != object.getClass()) {
            return false;
        }

        UploadPartId that = (UploadPartId) object;

        return partNumber == that.partNumber
                && Objects.equals(uploadId, that.uploadId);
    }


    // Generate hash code using both primary-key fields.
    @Override
    public int hashCode() {
        return Objects.hash(uploadId, partNumber);
    }
}
