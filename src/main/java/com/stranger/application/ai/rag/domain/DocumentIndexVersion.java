package com.stranger.application.ai.rag.domain;

import jakarta.persistence.*;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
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
    public void publish(Instant now) {

        requireStatus(DocumentIndexStatus.INDEXING);

        Objects.requireNonNull(
                now,
                "Publication timestamp cannot be null."
        );

        if (chunkCount <= 0) {

            throw new IllegalStateException(
                    "Cannot publish a document without indexed chunks."
            );
        }

        this.status = DocumentIndexStatus.PUBLISHED;

        this.publishedAt = now;

        this.failureCode = null;

        this.failureMessage = null;
    }


    /**
     * Marks this previously published version as superseded.
     *
     * Its original publication timestamp is preserved.
     */
    public void supersede() {

        requireStatus(DocumentIndexStatus.PUBLISHED);

        this.status = DocumentIndexStatus.SUPERSEDED;
    }


    // ============================================================
    // FAILURE AND RETRY
    // ============================================================

    /**
     * Marks an indexing attempt as failed.
     *
     * The previously published version remains untouched.
     */
    public void markFailed(
            String failureCode,
            String failureMessage
    ) {

        requireStatus(DocumentIndexStatus.INDEXING);

        this.status = DocumentIndexStatus.FAILED;

        this.failureCode = truncate(failureCode, 100);

        this.failureMessage = truncate(failureMessage, 1000);
    }


    /**
     * Resets a failed version for another indexing attempt.
     *
     * The worker must clean up any partially written vectors
     * belonging to this unpublished version before retrying.
     */
    public void restartIndexing() {

        requireStatus(DocumentIndexStatus.FAILED);

        this.status = DocumentIndexStatus.INDEXING;

        this.chunkCount = 0;

        this.failureCode = null;

        this.failureMessage = null;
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
    // JPA CALLBACKS
    // ============================================================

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
}