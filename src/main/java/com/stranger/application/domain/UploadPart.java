package com.stranger.application.domain;


import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Getter
@Entity
@Table(name = "upload_parts")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class UploadPart {

    @EmbeddedId
    private UploadPartId id;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    @Column(name = "checksum_sha256", nullable = false, length = 64)
    private String checksumSha256;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    public UploadPart(
            UUID uploadId,
            int partNumber,
            long sizeBytes,
            String checksumSha256
    ) {

        this.id = new UploadPartId(uploadId, partNumber);
        this.sizeBytes = sizeBytes;
        this.checksumSha256 = checksumSha256;
    }


    // Automatically set creation time before inserting the part.
    @PrePersist
    protected void onCreate() {
        this.createdAt = Instant.now();
    }


    public UUID getUploadId() {
        return id.getUploadId();
    }

    public int getPartNumber() {
        return id.getPartNumber();
    }

}
