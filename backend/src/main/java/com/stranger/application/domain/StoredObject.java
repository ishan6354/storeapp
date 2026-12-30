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

    @Column(name = "owner_id")
    private UUID ownerId;
    // Preview from which this permanent object was saved.
    // NULL for ordinary uploads.
    @Column(name = "source_preview_id", updatable = false)
    private UUID sourcePreviewId;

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

    @Enumerated(EnumType.STRING)
    @Column(name = "storage_mode", nullable = false, length = 20)
    private StorageMode storageMode = StorageMode.LOCAL;

    @Column(name = "deletion_lease_token")
    private UUID deletionLeaseToken;

    @Column(name = "deletion_lease_until")
    private Instant deletionLeaseUntil;



    public StoredObject(
            String originalFilename,
            String contentType,
            long sizeBytes,
            UUID ownerId
    ) {
        // Ordinary object uploads use local storage.
        this(
                originalFilename,
                contentType,
                sizeBytes,
                ownerId,
                StorageMode.LOCAL
        );
    }


    // Create an object with an explicitly selected storage mode.
    public StoredObject(
            String originalFilename,
            String contentType,
            long sizeBytes,
            UUID ownerId,
            StorageMode storageMode
    ) {
        this.id = UUID.randomUUID();
        this.originalFilename = originalFilename;
        this.contentType = contentType;
        this.sizeBytes = sizeBytes;

        // Every newly created object must have an owner.
        this.ownerId = java.util.Objects.requireNonNull(
                ownerId,
                "Object owner cannot be null"
        );

        // Reject an unspecified storage mode.
        this.storageMode = java.util.Objects.requireNonNull(
                storageMode,
                "Object storage mode cannot be null"
        );

        // Every new object starts in the UPLOADING state.
        this.status = ObjectStatus.UPLOADING;
    }


    /**
     * Creates a LOCAL object from a generated image preview.
     *
     * Unlike ordinary uploads, this constructor accepts a
     * preallocated object ID so that Save retries reuse the
     * same permanent object identifier.
     *
     * @param objectId reserved permanent object ID
     * @param originalFilename sanitized filename
     * @param contentType resolved content type
     * @param sizeBytes image size
     * @param ownerId authenticated object owner
     * @param sourcePreviewId originating preview ID
     */
    public StoredObject(
            UUID objectId,
            String originalFilename,
            String contentType,
            long sizeBytes,
            UUID ownerId,
            UUID sourcePreviewId
    ) {

        this.id = java.util.Objects.requireNonNull(
                objectId,
                "Object ID cannot be null."
        );

        this.originalFilename = originalFilename;
        this.contentType = contentType;
        this.sizeBytes = sizeBytes;

        this.ownerId = java.util.Objects.requireNonNull(
                ownerId,
                "Object owner cannot be null."
        );

        this.sourcePreviewId = java.util.Objects.requireNonNull(
                sourcePreviewId,
                "Source preview ID cannot be null."
        );

        this.storageMode = StorageMode.LOCAL;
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


    public void markDeleting() {
        this.status = ObjectStatus.DELETING;
    }

    public void markActive(String checksumSha256) {

        if (checksumSha256 == null || checksumSha256.length() != 64) {
            throw new IllegalArgumentException(
                    "Invalid SHA-256 checksum"
            );
        }

        this.checksumSha256 = checksumSha256;
        this.status = ObjectStatus.ACTIVE;
    }


    public void markFailed() {
        this.status = ObjectStatus.FAILED;
    }

    // Mark the object as permanently stored across independent storage nodes.
    public void markDistributedActive(String checksum) {

        markActive(checksum);

        this.storageMode = StorageMode.DISTRIBUTED;
    }

    /**
     * Activates a distributed object using its resolved content type.
     *
     * The resolved type comes from the uploaded file signature,
     * rather than relying on the client's MIME declaration.
     */
    public void markDistributedActive(
            String checksum,
            String resolvedContentType
    ) {

        if (resolvedContentType != null
                && !resolvedContentType.isBlank()) {

            this.contentType = resolvedContentType;
        }

        markDistributedActive(checksum);
    }

    // Claim an object for distributed deletion.
    public void claimDeletion(
            UUID leaseToken,
            Instant leaseUntil
    ) {

        if (this.status != ObjectStatus.DELETING) {
            throw new IllegalStateException(
                    "Only DELETING objects can receive a deletion lease."
            );
        }

        this.deletionLeaseToken = leaseToken;
        this.deletionLeaseUntil = leaseUntil;
    }


    // Check whether this coordinator still owns the deletion lease.
    public boolean ownsDeletionLease(
            UUID leaseToken,
            Instant now
    ) {

        return deletionLeaseToken != null
                && deletionLeaseToken.equals(leaseToken)
                && deletionLeaseUntil != null
                && deletionLeaseUntil.isAfter(now);
    }


    // Extend the current deletion lease.
    public void renewDeletionLease(Instant leaseUntil) {

        if (deletionLeaseToken == null || deletionLeaseUntil == null) {
            throw new IllegalStateException(
                    "Cannot renew a deletion lease that is not active."
            );
        }

        this.deletionLeaseUntil = leaseUntil;
    }


    // Release the deletion lease.
    public void releaseDeletionLease() {
        this.deletionLeaseToken = null;
        this.deletionLeaseUntil = null;
    }

}
