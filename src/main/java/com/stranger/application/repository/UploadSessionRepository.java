package com.stranger.application.repository;

import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;
import org.springframework.data.jpa.repository.JpaRepository;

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
}