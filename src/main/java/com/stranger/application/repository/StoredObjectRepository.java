package com.stranger.application.repository;
import java.time.Instant;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.jpa.repository.Modifying;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface StoredObjectRepository
        extends JpaRepository<StoredObject, UUID> {

    Optional<StoredObject> findByIdAndStatus(
            UUID id,
            ObjectStatus status
    );

    // Retrieve an object while acquiring an exclusive database lock.
    //
    // This prevents concurrent transactions from independently
    // modifying the same object's lifecycle or deletion state.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM StoredObject o WHERE o.id = :objectId")
    Optional<StoredObject> findForDeletion(
            @Param("objectId") UUID objectId
    );

    Page<StoredObject> findAllByStatus(
            ObjectStatus status,
            Pageable pageable
    );

    @Query(value = """
        SELECT o.id
        FROM objects o

        WHERE o.status = 'DELETING'

          -- The previous deletion lease must be absent or expired.
          AND (
              o.deletion_lease_until IS NULL
              OR o.deletion_lease_until <= CURRENT_TIMESTAMP
          )

          -- No active replica operation should remain.
          AND NOT EXISTS (
              SELECT 1
              FROM object_chunk_replicas r
              WHERE r.object_id = o.id
                AND (
                    (
                        r.repair_lease_until IS NOT NULL
                        AND r.repair_lease_until > CURRENT_TIMESTAMP
                    )
                    OR
                    (
                        r.verification_lease_until IS NOT NULL
                        AND r.verification_lease_until > CURRENT_TIMESTAMP
                    )
                    OR
                    (
                        r.cleanup_lease_until IS NOT NULL
                        AND r.cleanup_lease_until > CURRENT_TIMESTAMP
                    )
                )
          )

        ORDER BY
            o.updated_at ASC,
            o.id ASC

        LIMIT :batchSize
        """, nativeQuery = true)
    List<UUID> findExpiredDeletionCandidates(
            @Param("batchSize") int batchSize
    );

    // Find an object only if it belongs to the specified user.
    Optional<StoredObject> findByIdAndOwnerId(
            UUID objectId,
            UUID ownerId
    );

    
    /**
     * Finds the permanent object created from a generated preview.
     *
     * The unique database constraint on source_preview_id ensures
     * that only one permanent object can originate from a preview.
     */
    Optional<StoredObject> findBySourcePreviewId(UUID sourcePreviewId);
// Find an ACTIVE object belonging to a particular user.
    Optional<StoredObject> findByIdAndOwnerIdAndStatus(
            UUID objectId,
            UUID ownerId,
            ObjectStatus status
    );

    // ============================================================
    // LOCK OBJECT DURING AI JOB CREATION
    // ============================================================

    /**
     * Acquires an exclusive database lock while an AI job
     * referencing this object is being created.
     *
     * This serializes AI job creation against object deletion.
     *
     * The transaction must remain active until the AI job
     * has been persisted.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT storedObject
        FROM StoredObject storedObject
        WHERE storedObject.id = :objectId
          AND storedObject.ownerId = :ownerId
        """)
    Optional<StoredObject> findForAiJobCreation(
            @Param("objectId") UUID objectId,
            @Param("ownerId") UUID ownerId
    );

    // Retrieve only objects belonging to a particular user.
// Pagination prevents loading every object into memory.
    Page<StoredObject> findAllByOwnerIdAndStatus(
            UUID ownerId,
            ObjectStatus status,
            Pageable pageable
    );

    // Acquire a database write lock while checking ownership.
// Used when a user requests object deletion.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
    SELECT o
    FROM StoredObject o
    WHERE o.id = :objectId
      AND o.ownerId = :ownerId
    """)
    Optional<StoredObject> findForDeletionByIdAndOwnerId(
            @Param("objectId") UUID objectId,
            @Param("ownerId") UUID ownerId
    );

    // Acquire an exclusive lock on an object during upload completion.
// The caller must already hold the corresponding upload-session lock.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT storedObject
        FROM StoredObject storedObject
        WHERE storedObject.id = :objectId
        """)
    Optional<StoredObject> findForUploadCompletion(
            @Param("objectId") UUID objectId
    );

    // ============================================================
    // LOCK OBJECT DURING DOCUMENT INDEX PUBLICATION
    // ============================================================

    /**
     * Acquires an exclusive database lock on the StoreApp object.
     *
     * This serializes concurrent publication attempts for the
     * same object and prevents publication during deletion.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT storedObject
        FROM StoredObject storedObject
        WHERE storedObject.id = :objectId
        """)
    Optional<StoredObject> findForIndexPublication(
            @Param("objectId") UUID objectId
    );

    /**
     * Finds abandoned LOCAL uploads while locking their database rows.
     *
     * SKIP LOCKED ensures that an active uploader holding the same
     * row lock cannot be claimed by recovery.
     */
    @Query(value = """
        SELECT o.id
        FROM objects o
        WHERE o.status = 'UPLOADING'
          AND o.storage_mode = 'LOCAL'
          AND o.created_at <= :cutoff
        ORDER BY o.created_at ASC, o.id ASC
        LIMIT :batchSize
        FOR UPDATE OF o SKIP LOCKED
        """, nativeQuery = true)
    List<UUID> findStaleLocalUploadingObjectsForUpdate(
            @Param("cutoff") Instant cutoff,
            @Param("batchSize") int batchSize
    );

    /**
     * Transfers an abandoned LOCAL upload into the existing
     * deletion-recovery lifecycle.
     */
    @Transactional
    @Modifying(
            clearAutomatically = true,
            flushAutomatically = true
    )
    @Query(value = """
        UPDATE objects
        SET status = 'DELETING',
            updated_at = CURRENT_TIMESTAMP
        WHERE id = :objectId
          AND status = 'UPLOADING'
          AND storage_mode = 'LOCAL'
          AND created_at <= :cutoff
        """, nativeQuery = true)
    int markStaleLocalUploadForDeletion(
            @Param("objectId") UUID objectId,
            @Param("cutoff") Instant cutoff
    );

    /**
     * Marks an ordinary failed upload as FAILED without overwriting
     * a newer lifecycle state such as ACTIVE or DELETING.
     */
    @Transactional
    @Modifying(
            clearAutomatically = true,
            flushAutomatically = true
    )
    @Query(value = """
        UPDATE objects
        SET status = 'FAILED',
            updated_at = CURRENT_TIMESTAMP
        WHERE id = :objectId
          AND status = 'UPLOADING'
        """, nativeQuery = true)
    int markFailedIfStillUploading(
            @Param("objectId") UUID objectId
    );
    // ============================================================
    // OWNER-SCOPED BATCH OBJECT LOOKUP FOR IMAGE SEARCH
    // ============================================================

    /**
     * Retrieves only the requested owner's objects in the expected
     * lifecycle state. Used to resolve image-search results safely.
     */
    @Query("""
        SELECT storedObject
        FROM StoredObject storedObject
        WHERE storedObject.id IN :objectIds
          AND storedObject.ownerId = :ownerId
          AND storedObject.status = :status
        """)
    List<StoredObject> findAllByIdsAndOwnerIdAndStatus(
            @Param("objectIds") List<UUID> objectIds,
            @Param("ownerId") UUID ownerId,
            @Param("status") ObjectStatus status
    );

}