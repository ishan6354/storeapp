package com.stranger.application.ai.domain;

import jakarta.persistence.*;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Stores metadata for a temporary Stable Diffusion image.
 *
 * The actual PNG is stored separately in shared filesystem storage.
 *
 * No StoredObject is created until the owner explicitly saves it.
 */
@Entity
@Table(name = "ai_image_previews")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AiImagePreview {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "owner_id", nullable = false, updatable = false)
    private UUID ownerId;

    @Column(name = "ai_job_id", nullable = false, unique = true, updatable = false)
    private UUID aiJobId;

    /**
     * Object identifier reserved for the eventual Save operation.
     *
     * This is only an identifier. No permanent object record exists
     * until the owner saves the preview.
     */
    @Column(name = "target_object_id", nullable = false, unique = true, updatable = false)
    private UUID targetObjectId;

    @Column(name = "content_type", nullable = false, length = 255, updatable = false)
    private String contentType;

    @Column(name = "size_bytes", nullable = false, updatable = false)
    private long sizeBytes;

    @Column(name = "checksum_sha256", nullable = false, length = 64, updatable = false)
    private String checksumSha256;

    @Column(name = "width", nullable = false, updatable = false)
    private int width;

    @Column(name = "height", nullable = false, updatable = false)
    private int height;

    @Column(name = "generation_seed", updatable = false)
    private Long generationSeed;

    @Column(name = "generation_duration_ms", nullable = false, updatable = false)
    private long generationDurationMs;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private AiImagePreviewStatus status;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    // Timestamp indicating successful deletion of the temporary PNG.
    // NULL means physical cleanup is still pending.
    @Column(name = "file_deleted_at")
    private Instant fileDeletedAt;
    @Column(name = "saved_at")
    private Instant savedAt;

    @Column(name = "discarded_at")
    private Instant discardedAt;

    @Column(name = "expired_at")
    private Instant expiredAt;

    /**
     * Creates metadata for a successfully generated PNG preview.
     *
     * The preview ID and permanent object ID are allocated once.
     * Retries must reuse this entity rather than create another one.
     */
    public AiImagePreview(
            UUID previewId,
            UUID ownerId,
            UUID aiJobId,
            long sizeBytes,
            String checksumSha256,
            int width,
            int height,
            Long generationSeed,
            long generationDurationMs,
            Instant expiresAt
    ) {

        this.id = Objects.requireNonNull(
                previewId,
                "Preview ID cannot be null."
        );

        this.ownerId = Objects.requireNonNull(
                ownerId,
                "Preview owner cannot be null."
        );

        this.aiJobId = Objects.requireNonNull(
                aiJobId,
                "AI job ID cannot be null."
        );

        this.targetObjectId = UUID.randomUUID();

        // Stable Diffusion currently produces PNG images only.
        this.contentType = "image/png";

        if (sizeBytes <= 0) {
            throw new IllegalArgumentException(
                    "Preview size must be positive."
            );
        }

        if (checksumSha256 == null
                || !checksumSha256.matches("[0-9a-f]{64}")) {

            throw new IllegalArgumentException(
                    "Preview SHA-256 checksum is invalid."
            );
        }

        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "Preview dimensions must be positive."
            );
        }

        if (generationSeed != null && generationSeed < 0) {
            throw new IllegalArgumentException(
                    "Generation seed cannot be negative."
            );
        }

        if (generationDurationMs < 0) {
            throw new IllegalArgumentException(
                    "Generation duration cannot be negative."
            );
        }

        this.sizeBytes = sizeBytes;
        this.checksumSha256 = checksumSha256;
        this.width = width;
        this.height = height;
        this.generationSeed = generationSeed;
        this.generationDurationMs = generationDurationMs;

        this.createdAt = Instant.now();

        this.expiresAt = Objects.requireNonNull(
                expiresAt,
                "Preview expiration cannot be null."
        );

        if (!this.expiresAt.isAfter(this.createdAt)) {
            throw new IllegalArgumentException(
                    "Preview expiration must be in the future."
            );
        }

        this.status = AiImagePreviewStatus.READY;
    }

    /**
     * Marks a preview as permanently saved.
     */
    public void markSaved(Instant now) {

        requireReady();

        this.savedAt = Objects.requireNonNull(
                now,
                "Save timestamp cannot be null."
        );

        this.status = AiImagePreviewStatus.SAVED;
    }

    /**
     * Marks a preview as explicitly discarded.
     */
    public void markDiscarded(Instant now) {

        requireReady();

        this.discardedAt = Objects.requireNonNull(
                now,
                "Discard timestamp cannot be null."
        );

        this.status = AiImagePreviewStatus.DISCARDED;
    }

    /**
     * Marks a preview as expired.
     */
    public void markExpired(Instant now) {

        requireReady();

        Objects.requireNonNull(
                now,
                "Expiration timestamp cannot be null."
        );

        if (expiresAt.isAfter(now)) {
            throw new IllegalStateException(
                    "Preview has not reached its expiration time."
            );
        }

        this.expiredAt = now;
        this.status = AiImagePreviewStatus.EXPIRED;
    }

    /**
     * Determines whether the preview has reached its expiration time.
     */
    public boolean isExpiredAt(Instant now) {

        return status == AiImagePreviewStatus.READY
                && !expiresAt.isAfter(now);
    }

    /**
     * Records successful deletion of the temporary PNG.
     *
     * This operation is allowed only after the preview becomes terminal.
     */
    public void markFileDeleted(Instant now) {

        if (status == null
                || status == AiImagePreviewStatus.READY) {

            throw new IllegalStateException(
                    "A READY preview file cannot be marked as deleted."
            );
        }

        if (fileDeletedAt == null) {
            fileDeletedAt = Objects.requireNonNull(
                    now,
                    "File deletion timestamp cannot be null."
            );
        }
    }
    private void requireReady() {

        if (status != AiImagePreviewStatus.READY) {
            throw new IllegalStateException(
                    "Only READY previews can change lifecycle state."
            );
        }
    }
}