package com.stranger.application.ai.repository;

import com.stranger.application.ai.domain.AiImagePreview;
import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Database operations for generated image previews.
 *
 * PostgreSQL remains the authoritative source for preview ownership
 * and lifecycle state.
 */
public interface AiImagePreviewRepository
        extends JpaRepository<AiImagePreview, UUID> {

    /**
     * Retrieves a preview belonging to the authenticated owner.
     */
    Optional<AiImagePreview> findByIdAndOwnerId(
            UUID previewId,
            UUID ownerId
    );

    /**
     * Retrieves a preview and acquires an exclusive database lock.
     *
     * Save, Discard and expiration processing must serialize
     * lifecycle transitions using this lock.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT preview
        FROM AiImagePreview preview
        WHERE preview.id = :previewId
          AND preview.ownerId = :ownerId
        """)
    Optional<AiImagePreview> findByIdAndOwnerIdForUpdate(
            @Param("previewId") UUID previewId,
            @Param("ownerId") UUID ownerId
    );

    /**
     * Finds preview metadata associated with a generation job.
     */
    Optional<AiImagePreview> findByAiJobId(UUID aiJobId);

    /**
     * Retrieves expired READY previews while locking their rows.
     *
     * SKIP LOCKED allows multiple coordinators to run cleanup
     * without processing the same preview simultaneously.
     *
     * The caller must execute this query inside a transaction.
     */
    @Query(
            value = """
                SELECT *
                FROM ai_image_previews
                WHERE status = 'READY'
                  AND expires_at <= :now
                ORDER BY expires_at ASC, id ASC
                LIMIT :batchSize
                FOR UPDATE SKIP LOCKED
                """,
            nativeQuery = true
    )
    List<AiImagePreview> findExpiredReadyPreviewsForUpdate(
            @Param("now") Instant now,
            @Param("batchSize") int batchSize
    );

    /**
     * Retrieves terminal previews whose physical PNG files
     * have not yet been confirmed deleted.
     *
     * Multiple coordinators can execute cleanup concurrently.
     * PostgreSQL row locks and SKIP LOCKED prevent duplicate work.
     */
    @Query(
            value = """
                SELECT *
                FROM ai_image_previews
                WHERE status IN ('SAVED', 'DISCARDED', 'EXPIRED')
                  AND file_deleted_at IS NULL
                ORDER BY created_at ASC, id ASC
                LIMIT :batchSize
                FOR UPDATE SKIP LOCKED
                """,
            nativeQuery = true
    )
    List<AiImagePreview> findTerminalPreviewsPendingFileCleanupForUpdate(
            @Param("batchSize") int batchSize
    );}