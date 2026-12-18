package com.stranger.application.domain;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "upload_sessions")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Getter
public class UploadSession {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "object_id", nullable = false, updatable = false)
    private UUID objectId;

    @Column(name = "chunk_size", nullable = false)
    private long chunkSize;

    @Column(name = "total_parts", nullable = false)
    private int totalParts;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private UploadStatus status;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public UploadSession(
            UUID objectId,
            long chunkSize,
            int totalParts,
            Instant expiresAt
    ) {

        this.id = UUID.randomUUID();
        this.objectId = objectId;
        this.chunkSize = chunkSize;
        this.totalParts = totalParts;
        this.expiresAt = expiresAt;
        this.status = UploadStatus.IN_PROGRESS;
    }


    // Automatically initialize timestamps when inserting a new session.
    @PrePersist
    protected void onCreate() {

        Instant now = Instant.now();

        this.createdAt = now;
        this.updatedAt = now;
    }


    // Automatically update updatedAt whenever the entity is modified.
    @PreUpdate
    protected void onUpdate() {

        this.updatedAt = Instant.now();
    }


    // Change the session state when finalization begins.
    public void markCompleting() {
        this.status = UploadStatus.COMPLETING;
    }


    // Mark the session as successfully completed.
    public void markCompleted() {
        this.status = UploadStatus.COMPLETED;
    }


    // Mark the session as cancelled.
    public void markAborted() {
        this.status = UploadStatus.ABORTED;
    }

    // Return to IN_PROGRESS if completion fails and can be retried.
    public void markInProgress() {
        this.status = UploadStatus.IN_PROGRESS;
    }


    // Mark the session as expired.
    public void markExpired() {
        this.status = UploadStatus.EXPIRED;
    }



}
