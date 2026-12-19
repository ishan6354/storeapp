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

    @Column(name = "completion_lease_until")
    private Instant completionLeaseUntil;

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


    // Change the session state when finalization begins
    public void markCompleting(Instant leaseUntil) {
        this.status = UploadStatus.COMPLETING;
        this.completionLeaseUntil = leaseUntil;
    }
    public void renewCompletionLease(Instant leaseUntil) {

        if (this.status != UploadStatus.COMPLETING) {
            throw new IllegalStateException(
                    "Cannot renew a lease for a session not being completed."
            );
        }

        this.completionLeaseUntil = leaseUntil;
    }

    public void markCompleted() {
        this.status = UploadStatus.COMPLETED;
        this.completionLeaseUntil = null;
    }


    // Reset completion so it can be retried.
    public void markInProgress() {
        this.status = UploadStatus.IN_PROGRESS;
        this.completionLeaseUntil = null;
    }


    // Mark the session as cancelled.
    public void markAborted() {
        this.status = UploadStatus.ABORTED;
        this.completionLeaseUntil = null;
    }


    // Mark the session as expired.
    public void markExpired() {
        this.status = UploadStatus.EXPIRED;
        this.completionLeaseUntil = null;
    }
}
