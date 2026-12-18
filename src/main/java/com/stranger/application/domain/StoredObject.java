package com.stranger.application.domain;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "objects")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class StoredObject {

    @Id
    @Column(name = "id", updatable = false)
    private UUID id;

    @Column(name = "original_filename", nullable = false)
    private String originalFilename;

    @Column(name = "content_type")
    private String contentType;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    @Column(name = "checksum_sha256", length = 64)
    private String checksumSha256;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private ObjectStatus status;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;


  

    public StoredObject(
            String originalFilename,
            String contentType,
            long sizeBytes
    ) {

        this.id = UUID.randomUUID();
        this.originalFilename = originalFilename;
        this.contentType = contentType;
        this.sizeBytes = sizeBytes;
        this.status = ObjectStatus.UPLOADING;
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


    public void markActive() {
        this.status = ObjectStatus.ACTIVE;
    }


    public void markFailed() {
        this.status = ObjectStatus.FAILED;
    }

}
