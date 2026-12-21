package com.stranger.application.repository;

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
}