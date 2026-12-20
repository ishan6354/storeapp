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

    Page<StoredObject> findAllByStatus(
            ObjectStatus status,
            Pageable pageable
    );

    List<StoredObject> findAllByStatus(ObjectStatus status);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT storedObject
        FROM StoredObject storedObject
        WHERE storedObject.id = :objectId
        """)
    Optional<StoredObject> findForDeletion(
            @Param("objectId") UUID objectId
    );

    @Query(value = """
        SELECT id
        FROM objects
        WHERE status = 'DELETING'
          AND (
              deletion_lease_until IS NULL
              OR deletion_lease_until <= CURRENT_TIMESTAMP
          )
        ORDER BY
            updated_at ASC,
            id ASC
        LIMIT :batchSize
        """, nativeQuery = true)
    List<UUID> findExpiredDeletionCandidates(
            @Param("batchSize") int batchSize
    );
}