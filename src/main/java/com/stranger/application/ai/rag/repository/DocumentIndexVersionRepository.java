package com.stranger.application.ai.rag.repository;

import com.stranger.application.ai.rag.domain.DocumentIndexVersion;
import com.stranger.application.ai.rag.domain.DocumentIndexStatus;
import com.stranger.application.ai.rag.domain.DocumentSourceType;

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
 * Database operations for document indexing versions.
 *
 * PostgreSQL is the source of truth for publication status.
 */
public interface DocumentIndexVersionRepository
        extends JpaRepository<DocumentIndexVersion, UUID> {

    // ============================================================
    // FIND INDEXING VERSION BY AI JOB
    // ============================================================

    /**
     * Each indexing job is associated with one manifest.
     */
    Optional<DocumentIndexVersion> findByAiJobId(UUID aiJobId);


    // ============================================================
    // FIND A VERSION BELONGING TO A USER
    // ============================================================

    Optional<DocumentIndexVersion> findByIdAndOwnerId(
            UUID id,
            UUID ownerId
    );


    // ============================================================
    // FIND ALL VERSIONS FOR AN OBJECT
    // ============================================================

    List<DocumentIndexVersion>
    findAllByOwnerIdAndObjectIdAndSourceTypeOrderByCreatedAtDesc(
            UUID ownerId,
            UUID objectId,
            DocumentSourceType sourceType
    );


    // ============================================================
    // FIND CURRENTLY PUBLISHED VERSION
    // ============================================================

    Optional<DocumentIndexVersion>
    findByOwnerIdAndObjectIdAndSourceTypeAndStatus(
            UUID ownerId,
            UUID objectId,
            DocumentSourceType sourceType,
            DocumentIndexStatus status
    );


    // ============================================================
    // LOCK ONE VERSION FOR AN UPDATE
    // ============================================================

    /**
     * Prevents concurrent transactions from modifying
     * the same manifest row simultaneously.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT indexVersion
        FROM DocumentIndexVersion indexVersion
        WHERE indexVersion.id = :versionId
        """)
    Optional<DocumentIndexVersion> findByIdForUpdate(
            @Param("versionId") UUID versionId
    );


    // ============================================================
    // LOCK THE CURRENTLY PUBLISHED VERSION
    // ============================================================

    /**
     * Used during publication when replacing an older version.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT indexVersion
        FROM DocumentIndexVersion indexVersion
        WHERE indexVersion.ownerId = :ownerId
          AND indexVersion.objectId = :objectId
          AND indexVersion.sourceType = :sourceType
          AND indexVersion.status = :status
        """)
    Optional<DocumentIndexVersion> findPublishedVersionForUpdate(
            @Param("ownerId") UUID ownerId,
            @Param("objectId") UUID objectId,
            @Param("sourceType") DocumentSourceType sourceType,
            @Param("status") DocumentIndexStatus status
    );


    // ============================================================
    // FIND ALL VERSIONS IN A PARTICULAR STATE
    // ============================================================

    List<DocumentIndexVersion> findAllByStatusOrderByUpdatedAtAsc(
            DocumentIndexStatus status
    );

    // ============================================================
    // FIND AVAILABLE QDRANT CLEANUP TASKS
    // ============================================================

    /**
     * Finds cleanup tasks that are ready for processing.
     *
     * Eligible records:
     *
     * 1. PENDING tasks whose retry timestamp has arrived.
     * 2. IN_PROGRESS tasks whose worker lease has expired.
     *
     * SKIP LOCKED prevents multiple coordinators from claiming
     * the same database rows simultaneously.
     *
     * The calling service must execute this method inside
     * a transaction and assign new cleanup lease tokens.
     */
    @Query(
            value = """
                SELECT *
                FROM document_index_versions

                WHERE (
                    qdrant_cleanup_status = 'PENDING'
                    AND qdrant_cleanup_next_attempt_at <= :now
                )

                OR (
                    qdrant_cleanup_status = 'IN_PROGRESS'
                    AND qdrant_cleanup_lease_until <= :now
                )

                ORDER BY
                    qdrant_cleanup_next_attempt_at ASC,
                    updated_at ASC,
                    id ASC

                LIMIT :batchSize

                FOR UPDATE SKIP LOCKED
                """,
            nativeQuery = true
    )
    List<DocumentIndexVersion> findQdrantCleanupCandidatesForUpdate(
            @Param("now") Instant now,
            @Param("batchSize") int batchSize
    );
}