package com.stranger.application.domain;

import com.stranger.application.exception.UploadSessionNotFoundException;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Duration;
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

    // Expiration timestamp of the current completion owner's lease.
    @Column(name = "completion_lease_until")
    private Instant completionLeaseUntil;

    // Unique identifier of the worker that currently owns completion.
    @Column(name = "completion_lease_token")
    private UUID completionLeaseToken;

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

    // Begin completion with a unique owner token and an expiration timestamp.
    public void markCompleting(UUID leaseToken, Instant leaseUntil) {

        if (this.status != UploadStatus.IN_PROGRESS) {
            throw new IllegalStateException(
                    "Only an IN_PROGRESS session can begin completion."
            );
        }

        if (leaseToken == null || leaseUntil == null) {
            throw new IllegalArgumentException(
                    "Completion lease token and expiration are required."
            );
        }

        this.status = UploadStatus.COMPLETING;
        this.completionLeaseToken = leaseToken;
        this.completionLeaseUntil = leaseUntil;
    }

    // Extend the lease only when the caller still owns the completion attempt.
    public void renewCompletionLease(
            UUID expectedLeaseToken,
            Instant leaseUntil
    ) {

        requireCurrentCompletionLease(expectedLeaseToken);

        if (leaseUntil == null) {
            throw new IllegalArgumentException(
                    "Completion lease expiration is required."
            );
        }

        this.completionLeaseUntil = leaseUntil;
    }

    // Complete the upload only when the supplied token owns the lease.
    public void markCompleted(UUID expectedLeaseToken) {

        requireCurrentCompletionLease(expectedLeaseToken);

        this.status = UploadStatus.COMPLETED;
        clearCompletionLease();
    }

    // Allow the current completion owner to reset its failed attempt.
    public void markInProgress(UUID expectedLeaseToken) {

        requireCurrentCompletionLease(expectedLeaseToken);

        this.status = UploadStatus.IN_PROGRESS;
        clearCompletionLease();
    }

    // Allow the recovery worker to revoke an expired completion attempt.
    //
    // UploadRecoveryService must first verify that the lease has expired
    // while holding the upload-session database lock.
    public void markInProgress() {

        this.status = UploadStatus.IN_PROGRESS;
        clearCompletionLease();
    }

    // Mark the session as cancelled.
    public void markAborted() {

        this.status = UploadStatus.ABORTED;
        clearCompletionLease();
    }

    // Mark the session as expired.
    public void markExpired() {

        this.status = UploadStatus.EXPIRED;
        clearCompletionLease();
    }

    // Verify that the caller still owns the current completion attempt.
    private void requireCurrentCompletionLease(UUID expectedLeaseToken) {

        if (this.status != UploadStatus.COMPLETING
                || expectedLeaseToken == null
                || this.completionLeaseToken == null
                || !this.completionLeaseToken.equals(expectedLeaseToken)) {

            throw new IllegalStateException(
                    "The completion operation no longer owns this lease."
            );
        }
    }

    // Clear both fields together so the entity cannot retain a partial lease.
    private void clearCompletionLease() {

        this.completionLeaseToken = null;
        this.completionLeaseUntil = null;
    }
}