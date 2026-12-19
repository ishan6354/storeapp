package com.stranger.application.repository;

import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface UploadSessionRepository
        extends JpaRepository<UploadSession, UUID> {

    // Find an upload session only if it has the expected status.
    Optional<UploadSession> findByIdAndStatus(
            UUID id,
            UploadStatus status
    );

    // Find the upload session associated with an object.
    Optional<UploadSession> findByObjectId(UUID objectId);

    // Find sessions that have expired and still need cleanup.
    List<UploadSession> findAllByStatusAndExpiresAtBefore(
            UploadStatus status,
            Instant currentTime
    );

    List<UploadSession> findAllByStatusInAndUpdatedAtBefore(
            List<UploadStatus> statuses,
            Instant cutoff
    );

    List<UploadSession> findAllByStatusAndCompletionLeaseUntilBefore(
            UploadStatus status,
            Instant currentTime
    );

    List<UploadSession> findAllByStatusIn(
            List<UploadStatus> statuses
    );

    List<UploadSession> findAllByStatus(UploadStatus status);

    // Allows multiple part uploads to read-lock the same session concurrently.
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT s FROM UploadSession s WHERE s.id = :uploadId")
    Optional<UploadSession> findForPartUpload(
            @Param("uploadId") UUID uploadId
    );


    // Obtains an exclusive lock while the session transitions to COMPLETING.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM UploadSession s WHERE s.id = :uploadId")
    Optional<UploadSession> findForCompletion(
            @Param("uploadId") UUID uploadId
    );
}