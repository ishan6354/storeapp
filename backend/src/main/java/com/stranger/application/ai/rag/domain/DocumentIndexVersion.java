package com.stranger.application.ai.rag.domain;

import jakarta.persistence.*;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

/**
 * Represents one indexing version of a StoreApp object.
 *
 * Important:
 *
 * A StoreApp object can have multiple indexing versions,
 * but only one version can be PUBLISHED for a given source type.
 *
 * PostgreSQL determines which version is searchable.
 */
@Entity
@Table(name = "document_index_versions")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class DocumentIndexVersion {

    // ============================================================
    // IDENTIFIERS
    // ============================================================

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "owner_id", nullable = false, updatable = false)
    private UUID ownerId;

    @Column(name = "object_id", nullable = false, updatable = false)
    private UUID objectId;

    @Column(name = "ai_job_id", nullable = false, updatable = false)
    private UUID aiJobId;


    // ============================================================
    // DOCUMENT IDENTITY
    // ============================================================

    @Column(
            name = "document_checksum",
            nullable = false,
            length = 64,
            updatable = false
    )
    private String documentChecksum;

    @Enumerated(EnumType.STRING)
    @Column(name = "source_type", nullable = false, length = 20)
    private DocumentSourceType sourceType;


    // ============================================================
    // INDEXING STATUS
    // ============================================================

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private DocumentIndexStatus status;

    @Column(name = "chunk_count", nullable = false)
    private int chunkCount;

    @Column(name = "published_attempt_number")
    private Integer publishedAttemptNumber;


    // ============================================================
    // FAILURE INFORMATION
    // ============================================================

    @Column(name = "failure_code", length = 100)
    private String failureCode;

    @Column(name = "failure_message", length = 1000)
    private String failureMessage;


    // ============================================================
    // TIMESTAMPS
    // ============================================================

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "published_at")
    private Instant publishedAt;


    // ============================================================
    // OPTIMISTIC LOCKING
    // ============================================================

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    // ============================================================
    // QDRANT CLEANUP
    // ============================================================

    @Enumerated(EnumType.STRING)
    @Column(
            name = "qdrant_cleanup_status",
            nullable = false,
            length = 20
    )
    private QdrantCleanupStatus qdrantCleanupStatus =
            QdrantCleanupStatus.NOT_REQUIRED;

    @Column(
            name = "qdrant_cleanup_attempt_count",
            nullable = false
    )
    private int qdrantCleanupAttemptCount;

    @Column(
            name = "qdrant_cleanup_next_attempt_at",
            nullable = false
    )
    private Instant qdrantCleanupNextAttemptAt;

    @Column(name = "qdrant_cleanup_last_attempt_at")
    private Instant qdrantCleanupLastAttemptAt;

    @Column(name = "qdrant_cleanup_lease_token")
    private UUID qdrantCleanupLeaseToken;

    @Column(name = "qdrant_cleanup_lease_until")
    private Instant qdrantCleanupLeaseUntil;

    @Column(name = "qdrant_cleanup_error", length = 1000)
    private String qdrantCleanupError;


    // ============================================================
    // CONSTRUCTOR
    // ============================================================

    /**
     * Creates a new indexing version.
     *
     * Every new version starts in INDEXING state.
     */
    public DocumentIndexVersion(
            UUID ownerId,
            UUID objectId,
            UUID aiJobId,
            String documentChecksum,
            DocumentSourceType sourceType
    ) {

        this.ownerId = Objects.requireNonNull(
                ownerId,
                "Document owner cannot be null."
        );

        this.objectId = Objects.requireNonNull(
                objectId,
                "Document object ID cannot be null."
        );

        this.aiJobId = Objects.requireNonNull(
                aiJobId,
                "AI job ID cannot be null."
        );

        this.sourceType = Objects.requireNonNull(
                sourceType,
                "Document source type cannot be null."
        );

        if (documentChecksum == null
                || !documentChecksum.matches("[0-9a-fA-F]{64}")) {

            throw new IllegalArgumentException(
                    "Document checksum must be a valid SHA-256 hash."
            );
        }

        this.id = UUID.randomUUID();

        this.documentChecksum = documentChecksum.toLowerCase();

        this.status = DocumentIndexStatus.INDEXING;

        this.chunkCount = 0;
    }


    // ============================================================
    // INDEXING PROGRESS
    // ============================================================

    /**
     * Records the number of chunks successfully stored in Qdrant.
     *
     * This does not publish the document.
     */
    public void recordIndexedChunks(int chunkCount) {

        requireStatus(DocumentIndexStatus.INDEXING);

        if (chunkCount < 0) {

            throw new IllegalArgumentException(
                    "Chunk count cannot be negative."
            );
        }

        this.chunkCount = chunkCount;
    }


    // ============================================================
    // PUBLICATION
    // ============================================================

    /**
     * Makes this indexing version searchable.
     *
     * Must only be called after all chunks have been stored
     * and the corresponding AI job lease has been verified.
     */
    public void publish(Instant now, int attemptNumber) {

        requireStatus(DocumentIndexStatus.INDEXING);

        Objects.requireNonNull(
                now,
                "Publication timestamp cannot be null."
        );

        if (attemptNumber < 1) {
            throw new IllegalArgumentException(
                    "Published attempt number must be positive."
            );
        }

        if (chunkCount <= 0) {

            throw new IllegalStateException(
                    "Cannot publish a document without indexed chunks."
            );
        }

        this.status = DocumentIndexStatus.PUBLISHED;

        this.publishedAt = now;
        this.publishedAttemptNumber = attemptNumber;

        this.failureCode = null;

        this.failureMessage = null;
    }


    /**
     * Marks this previously published version as superseded.
     *
     * Its original publication timestamp is preserved.
     *
     * Superseded versions automatically enter the Qdrant
     * cleanup queue.
     */
    public void supersede() {

        requireStatus(DocumentIndexStatus.PUBLISHED);

        this.status = DocumentIndexStatus.SUPERSEDED;

        scheduleQdrantCleanup();
    }


    // ============================================================
    // ============================================================
    // OBJECT DELETION PREPARATION
    // ============================================================

    /**
     * Prepares this manifest for permanent source-object deletion.
     *
     * INDEXING:
     * Marks the stopped indexing attempt as failed.
     *
     * PUBLISHED:
     * Supersedes the published version and schedules cleanup.
     *
     * FAILED / SUPERSEDED:
     * Preserves existing cleanup progress. If cleanup was never
     * scheduled, schedules an idempotent Qdrant deletion.
     */
    public void prepareForObjectDeletion() {

        if (this.status == DocumentIndexStatus.PUBLISHED) {

            supersede();
            return;
        }

        if (this.status == DocumentIndexStatus.INDEXING) {

            markFailed(
                    "SOURCE_OBJECT_DELETING",
                    "The source object is being permanently deleted."
            );

            return;
        }

        if (this.status != DocumentIndexStatus.FAILED
                && this.status != DocumentIndexStatus.SUPERSEDED) {

            throw new IllegalStateException(
                    "Unsupported manifest state during object deletion: "
                            + this.status
            );
        }

        if (this.qdrantCleanupStatus == QdrantCleanupStatus.NOT_REQUIRED) {
            scheduleQdrantCleanup();
        }
    }

    // FAILURE AND RETRY
    // ============================================================

    /**
     * Marks an indexing attempt as failed.
     *
     * The previously published version remains untouched.
     */
    /**
     * Marks an indexing attempt as failed.
     *
     * Partially uploaded Qdrant vectors must eventually be removed.
     */
    public void markFailed(
            String failureCode,
            String failureMessage
    ) {

        requireStatus(DocumentIndexStatus.INDEXING);

        this.status = DocumentIndexStatus.FAILED;

        this.publishedAttemptNumber = null;

        this.failureCode = truncate(failureCode, 100);

        this.failureMessage = truncate(failureMessage, 1000);

        scheduleQdrantCleanup();
    }
    // ============================================================
    // VALIDATION
    // ============================================================

    private void requireStatus(DocumentIndexStatus expectedStatus) {

        if (this.status != expectedStatus) {

            throw new IllegalStateException(
                    "Expected indexing status "
                            + expectedStatus
                            + " but found "
                            + this.status
            );
        }
    }


    private String truncate(String value, int maximumLength) {

        if (value == null) {
            return null;
        }

        return value.length() <= maximumLength
                ? value
                : value.substring(0, maximumLength);
    }

    // ============================================================
    // QDRANT CLEANUP LIFECYCLE
    // ============================================================

    /**
     * Adds this version to the durable cleanup queue.
     *
     * Called when a published version becomes SUPERSEDED
     * or an indexing attempt becomes FAILED.
     */
    private void scheduleQdrantCleanup() {

        this.qdrantCleanupStatus = QdrantCleanupStatus.PENDING;

        this.qdrantCleanupNextAttemptAt =
                Instant.now().truncatedTo(ChronoUnit.MICROS);

        this.qdrantCleanupLeaseToken = null;

        this.qdrantCleanupLeaseUntil = null;

        this.qdrantCleanupError = null;
    }


    /**
     * Claims this cleanup task for one worker.
     *
     * An expired IN_PROGRESS task can be claimed again.
     *
     * The token prevents an older worker from completing
     * cleanup after another worker has taken ownership.
     */
    public void claimQdrantCleanup(
            UUID leaseToken,
            Instant now,
            Instant leaseUntil
    ) {

        Objects.requireNonNull(
                leaseToken,
                "Cleanup lease token cannot be null."
        );

        Objects.requireNonNull(
                now,
                "Current timestamp cannot be null."
        );

        Objects.requireNonNull(
                leaseUntil,
                "Cleanup lease expiration cannot be null."
        );

        now = now.truncatedTo(ChronoUnit.MICROS);
        leaseUntil = leaseUntil.truncatedTo(ChronoUnit.MICROS);

        boolean pendingAndAvailable =
                qdrantCleanupStatus == QdrantCleanupStatus.PENDING
                        && qdrantCleanupNextAttemptAt != null
                        && !qdrantCleanupNextAttemptAt.isAfter(now);

        boolean previousLeaseExpired =
                qdrantCleanupStatus == QdrantCleanupStatus.IN_PROGRESS
                        && qdrantCleanupLeaseUntil != null
                        && !qdrantCleanupLeaseUntil.isAfter(now);

        if (!pendingAndAvailable && !previousLeaseExpired) {

            throw new IllegalStateException(
                    "Qdrant cleanup is not currently available. "
                            + "id=" + id
                            + ", status=" + qdrantCleanupStatus
                            + ", nextAttemptAt=" + qdrantCleanupNextAttemptAt
                            + ", leaseUntil=" + qdrantCleanupLeaseUntil
                            + ", now=" + now
                            + ", pendingAndAvailable=" + pendingAndAvailable
                            + ", previousLeaseExpired=" + previousLeaseExpired
            );
        }

        if (!leaseUntil.isAfter(now)) {

            throw new IllegalArgumentException(
                    "Cleanup lease must expire in the future."
            );
        }

        this.qdrantCleanupStatus = QdrantCleanupStatus.IN_PROGRESS;

        this.qdrantCleanupLeaseToken = leaseToken;

        this.qdrantCleanupLeaseUntil = leaseUntil;

        this.qdrantCleanupAttemptCount++;

        this.qdrantCleanupLastAttemptAt = now;

        this.qdrantCleanupError = null;
    }


    /**
     * Checks whether a worker still owns the cleanup lease.
     */
    public boolean ownsQdrantCleanupLease(
            UUID expectedToken,
            Instant now
    ) {

        now = now.truncatedTo(ChronoUnit.MICROS);

        return qdrantCleanupStatus == QdrantCleanupStatus.IN_PROGRESS
                && expectedToken != null
                && expectedToken.equals(qdrantCleanupLeaseToken)
                && qdrantCleanupLeaseUntil != null
                && qdrantCleanupLeaseUntil.isAfter(now);
    }


    /**
     * Records successful Qdrant cleanup.
     *
     * Only the current lease owner can complete the task.
     */
    public void completeQdrantCleanup(
            UUID expectedToken,
            Instant now
    ) {

        if (!ownsQdrantCleanupLease(expectedToken, now)) {

            throw new IllegalStateException(
                    "Cannot complete Qdrant cleanup without an active lease."
            );
        }

        this.qdrantCleanupStatus = QdrantCleanupStatus.COMPLETED;

        this.qdrantCleanupLeaseToken = null;

        this.qdrantCleanupLeaseUntil = null;

        this.qdrantCleanupError = null;
    }


    /**
     * Schedules another cleanup attempt after a failure.
     */
    public void retryQdrantCleanup(
            UUID expectedToken,
            Instant now,
            Instant nextAttemptAt,
            String errorMessage
    ) {

        if (!ownsQdrantCleanupLease(expectedToken, now)) {

            throw new IllegalStateException(
                    "Cannot retry cleanup without an active lease."
            );
        }

        Objects.requireNonNull(
                nextAttemptAt,
                "Next cleanup attempt timestamp cannot be null."
        );

        now = now.truncatedTo(ChronoUnit.MICROS);
        nextAttemptAt = nextAttemptAt.truncatedTo(ChronoUnit.MICROS);

        if (nextAttemptAt.isBefore(now)) {

            throw new IllegalArgumentException(
                    "Next cleanup attempt cannot be in the past."
            );
        }

        this.qdrantCleanupStatus = QdrantCleanupStatus.PENDING;

        this.qdrantCleanupNextAttemptAt = nextAttemptAt;

        this.qdrantCleanupLeaseToken = null;

        this.qdrantCleanupLeaseUntil = null;

        this.qdrantCleanupError = truncate(errorMessage, 1000);
    }





    // ============================================================
    // JPA CALLBACKS
    // ============================================================

    @PrePersist
    protected void onCreate() {

        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);

        this.createdAt = now;

        this.updatedAt = now;

        if (this.qdrantCleanupNextAttemptAt == null) {
            this.qdrantCleanupNextAttemptAt = now;
        }
    }


    @PreUpdate
    protected void onUpdate() {

        this.updatedAt = Instant.now();
    }

}