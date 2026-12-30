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

    // Expiration time of the current repair claim.
    // Null means no active repair lease exists.
    @Column(name = "repair_lease_until")
    private Instant repairLeaseUntil;

    // Unique identifier of the repair operation currently owning this replica.
    @Column(name = "repair_lease_token")
    private UUID repairLeaseToken;

    @Column(name = "last_verification_attempt_at")
    private Instant lastVerificationAttemptAt;

    @Column(name = "last_verified_at")
    private Instant lastVerifiedAt;

    @Column(name = "verification_lease_token")
    private UUID verificationLeaseToken;

    @Column(name = "verification_lease_until")
    private Instant verificationLeaseUntil;

    @Column(name = "cleanup_lease_token")
    private UUID cleanupLeaseToken;

    @Column(name = "cleanup_lease_until")
    private Instant cleanupLeaseUntil;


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

    // Used when an ordinary storage attempt begins.
    public void markPending() {
        this.status = ChunkReplicaStatus.PENDING;
        this.repairLeaseUntil = null;
        this.repairLeaseToken = null;

        // A pending replica must not retain an old verification claim.
        releaseVerificationLease();
    }

    // Mark the replica as successfully stored.
    public void markAvailable() {
        this.status = ChunkReplicaStatus.AVAILABLE;
        this.repairLeaseUntil = null;
        this.repairLeaseToken = null;

        releaseVerificationLease();
    }

    // Mark the storage attempt as failed.
    public void markFailed() {
        this.status = ChunkReplicaStatus.FAILED;
        this.repairLeaseUntil = null;
        this.repairLeaseToken = null;

        releaseVerificationLease();
    }


    // Assign this replica to a particular repair operation.
    public void markRepairPending(
            Instant leaseUntil,
            UUID leaseToken
    ) {
        this.status = ChunkReplicaStatus.PENDING;
        this.repairLeaseUntil = leaseUntil;
        this.repairLeaseToken = leaseToken;

        releaseVerificationLease();
    }

    // Extend the current repair lease without changing its ownership token.
    public void renewRepairLease(Instant leaseUntil) {

        // Only a replica currently undergoing repair can renew its lease.
        if (this.status != ChunkReplicaStatus.PENDING) {
            throw new IllegalStateException(
                    "Only a PENDING replica can renew its repair lease."
            );
        }

        this.repairLeaseUntil = leaseUntil;
    }
    // Record that the storage node explicitly confirmed the chunk is missing.
    public void markMissing() {
        this.status = ChunkReplicaStatus.MISSING;

        // Clear any repair lease associated with this replica.
        this.repairLeaseUntil = null;
        this.repairLeaseToken = null;

        releaseVerificationLease();
        releaseCorruptCleanup();
    }

    // Record that the stored chunk failed integrity verification.
    public void markCorrupt() {
        this.status = ChunkReplicaStatus.CORRUPT;

        // Clear any repair lease associated with this replica.
        this.repairLeaseUntil = null;
        this.repairLeaseToken = null;

        releaseVerificationLease();
    }

    // Record every verification attempt, including unsuccessful attempts.
    public void markVerificationAttempted() {
        this.lastVerificationAttemptAt = Instant.now();
    }

    // Record successful verification and release the verification lease.
    public void markVerified() {
        this.lastVerifiedAt = Instant.now();

        releaseVerificationLease();
    }

    /*
     * Record successful verification while retaining the lease.
     *
     * Corrupt-replica cleanup uses this method because it must
     * protect the verified copy until the damaged copy is deleted.
     */
    public void markVerifiedAndRetainLease() {
        this.lastVerifiedAt = Instant.now();
    }

    /*
     * Confirms that the supplied coordinator owns an active
     * verification lease and successfully verified this replica
     * during the current verification attempt.
     */
    public boolean ownsVerifiedVerificationLease(
            UUID leaseToken,
            Instant now
    ) {
        return ownsVerificationLease(leaseToken, now)
                && lastVerificationAttemptAt != null
                && lastVerifiedAt != null
                && !lastVerifiedAt.isBefore(lastVerificationAttemptAt);
    }

    // Claim this replica for verification.
    public void claimVerification(
            UUID leaseToken,
            Instant leaseUntil
    ) {
        this.verificationLeaseToken = leaseToken;
        this.verificationLeaseUntil = leaseUntil;

        // Record when this verification attempt started.
        this.markVerificationAttempted();
    }


    // Extend the current verification lease.
    public void renewVerificationLease(Instant leaseUntil) {

        // Only AVAILABLE replicas can undergo verification.
        if (this.status != ChunkReplicaStatus.AVAILABLE) {
            throw new IllegalStateException(
                    "Only an AVAILABLE replica can renew its verification lease."
            );
        }

        // A verification lease must already have an owner.
        if (this.verificationLeaseToken == null
                || this.verificationLeaseUntil == null) {
            throw new IllegalStateException(
                    "Cannot renew a verification lease that is not active."
            );
        }

        this.verificationLeaseUntil = leaseUntil;
    }

    // Check whether the supplied token still owns an unexpired lease.
    public boolean ownsVerificationLease(
            UUID leaseToken,
            Instant now
    ) {
        return verificationLeaseToken != null
                && verificationLeaseToken.equals(leaseToken)
                && verificationLeaseUntil != null
                && verificationLeaseUntil.isAfter(now);
    }

    // Release the verification lease.
    public void releaseVerificationLease() {
        this.verificationLeaseToken = null;
        this.verificationLeaseUntil = null;
    }

    // Claim a corrupted replica for physical-file cleanup.
    public void claimCorruptCleanup(
            UUID leaseToken,
            Instant leaseUntil
    ) {

        if (this.status != ChunkReplicaStatus.CORRUPT) {
            throw new IllegalStateException(
                    "Only CORRUPT replicas can undergo cleanup."
            );
        }

        this.cleanupLeaseToken = leaseToken;
        this.cleanupLeaseUntil = leaseUntil;
    }


    // Check whether this operation still owns the cleanup lease.
    public boolean ownsCorruptCleanup(
            UUID leaseToken,
            Instant now
    ) {

        return cleanupLeaseToken != null
                && cleanupLeaseToken.equals(leaseToken)
                && cleanupLeaseUntil != null
                && cleanupLeaseUntil.isAfter(now);
    }


    // Release the cleanup lease.
    public void releaseCorruptCleanup() {
        this.cleanupLeaseToken = null;
        this.cleanupLeaseUntil = null;
    }

    /**
     * Attempts to claim the cleanup lease for this replica.
     *
     * This generic lease can protect both corrupt-replica cleanup
     * and excess-replica cleanup.
     *
     * Returns false if another worker currently owns the lease.
     */
    public boolean tryClaimCleanup(
            UUID leaseToken,
            Instant leaseUntil
    ) {

        // Validate the lease information.
        if (leaseToken == null || leaseUntil == null) {
            throw new IllegalArgumentException(
                    "Cleanup lease token and expiry cannot be null."
            );
        }

        Instant now = Instant.now();

        // An existing unexpired lease means another worker owns cleanup.
        if (cleanupLeaseToken != null
                && cleanupLeaseUntil != null
                && cleanupLeaseUntil.isAfter(now)) {

            return false;
        }

        // Assign the new cleanup lease.
        this.cleanupLeaseToken = leaseToken;
        this.cleanupLeaseUntil = leaseUntil;

        return true;
    }

    /**
     * Checks whether the supplied worker still owns the cleanup lease.
     */
    public boolean ownsCleanup(
            UUID leaseToken,
            Instant now
    ) {

        return leaseToken != null
                && leaseToken.equals(cleanupLeaseToken)
                && cleanupLeaseUntil != null
                && cleanupLeaseUntil.isAfter(now);
    }

    /**
     * Releases the cleanup lease.
     */
    public void releaseCleanup() {

        this.cleanupLeaseToken = null;
        this.cleanupLeaseUntil = null;
    }

}
