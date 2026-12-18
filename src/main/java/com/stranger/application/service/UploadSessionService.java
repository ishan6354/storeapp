package com.stranger.application.service;

import com.stranger.application.domain.StoredObject;
import com.stranger.application.domain.UploadPart;
import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;
import com.stranger.application.exception.*;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadPartRepository;
import com.stranger.application.repository.UploadSessionRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

@Service
public class UploadSessionService {

    private final StoredObjectRepository objectRepository;
    private final UploadSessionRepository sessionRepository;
    private final UploadPartRepository partRepository;

    private final long chunkSize;
    private final long sessionTtlHours;


    public UploadSessionService(
            StoredObjectRepository objectRepository,
            UploadSessionRepository sessionRepository,
            UploadPartRepository partRepository,

            @Value("${storeapp.upload.chunk-size:10485760}")
            long chunkSize,

            @Value("${storeapp.upload.session-ttl-hours:24}")
            long sessionTtlHours
    ) {

        this.objectRepository = objectRepository;
        this.sessionRepository = sessionRepository;
        this.partRepository = partRepository;

        this.chunkSize = chunkSize;
        this.sessionTtlHours = sessionTtlHours;
    }


    // Initialize a new multipart upload.
    @Transactional
    public UploadSession initializeUpload(
            String originalFilename,
            String contentType,
            long totalSizeBytes
    ) {

        // Validate the uploaded file's total size.
        if (totalSizeBytes <= 0) {
            throw new InvalidUploadException(
                    "File size must be greater than zero."
            );
        }

        // Validate storage configuration.
        if (chunkSize <= 0 || sessionTtlHours <= 0) {
            throw new IllegalStateException(
                    "Invalid multipart upload configuration."
            );
        }

        // Sanitize the original filename.
        String filename = sanitizeFilename(originalFilename);

        // Calculate the number of required chunks.
        long totalPartsLong = 1 + ((totalSizeBytes - 1) / chunkSize);

        if (totalPartsLong > Integer.MAX_VALUE) {
            throw new InvalidUploadException(
                    "File requires too many upload parts."
            );
        }

        int totalParts = (int) totalPartsLong;

        // Create the object metadata.
        StoredObject object = new StoredObject(
                filename,
                contentType,
                totalSizeBytes
        );

        // Persist the object before creating its upload session.
        StoredObject savedObject = objectRepository.saveAndFlush(object);

        // Calculate the upload session expiration time.
        Instant expiresAt = Instant.now()
                .plus(Duration.ofHours(sessionTtlHours));

        // Create the upload session.
        UploadSession session = new UploadSession(
                savedObject.getId(),
                chunkSize,
                totalParts,
                expiresAt
        );

        // Persist and return the session.
        return sessionRepository.saveAndFlush(session);
    }

    @Transactional
    public UploadSession getActiveSessionForPartUpload(UUID uploadId) {

        // Acquire a shared lock that remains held until the calling
        // UploadPartService transaction completes.
        UploadSession session = sessionRepository.findForPartUpload(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        if (session.getStatus() != UploadStatus.IN_PROGRESS) {
            throw new ObjectStateConflictException(
                    "Upload session is not accepting new parts."
            );
        }

        if (!session.getExpiresAt().isAfter(Instant.now())) {
            throw new UploadSessionExpiredException(uploadId);
        }

        return session;
    }

    @Transactional
    public UploadSession beginCompletion(UUID uploadId) {

        // Acquire an exclusive lock on the upload session.
        UploadSession session = sessionRepository.findForCompletion(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        // Only sessions currently accepting uploads can be completed.
        if (session.getStatus() != UploadStatus.IN_PROGRESS) {
            throw new ObjectStateConflictException(
                    "Upload session cannot be completed in its current state."
            );
        }

        // Reject expired sessions.
        if (!session.getExpiresAt().isAfter(Instant.now())) {
            throw new UploadSessionExpiredException(uploadId);
        }

        // Prevent additional parts from being uploaded.
        session.markCompleting();

        return sessionRepository.saveAndFlush(session);
    }

    @Transactional
    public StoredObject finishCompletion(
            UUID uploadId,
            String checksum
    ) {

        // Retrieve the session under an exclusive lock.
        UploadSession session = sessionRepository.findForCompletion(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        if (session.getStatus() != UploadStatus.COMPLETING) {
            throw new ObjectStateConflictException(
                    "Upload session is not being completed."
            );
        }

        // Retrieve the object associated with this upload.
        StoredObject object = objectRepository
                .findById(session.getObjectId())
                .orElseThrow(
                        () -> new ObjectNotFoundException(session.getObjectId())
                );

        // Store the final checksum and make the object available.
        object.markActive(checksum);

        // Mark the upload session as successfully completed.
        session.markCompleted();

        // Both database updates belong to the same transaction.
        objectRepository.saveAndFlush(object);
        sessionRepository.saveAndFlush(session);

        return object;
    }

    @Transactional
    public void resetCompletion(UUID uploadId) {

        UploadSession session = sessionRepository.findForCompletion(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        // Only reset sessions that are still being completed.
        if (session.getStatus() == UploadStatus.COMPLETING) {

            session.markInProgress();

            sessionRepository.saveAndFlush(session);
        }
    }


    // Retrieve an upload session using its UUID.
    public UploadSession getUploadSession(UUID uploadId) {

        return sessionRepository.findById(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );
    }


    // Retrieve a session that is still accepting uploaded parts.
    public UploadSession getActiveSession(UUID uploadId) {

        UploadSession session = getUploadSession(uploadId);

        // Reject sessions that are no longer accepting parts.
        if (session.getStatus() != UploadStatus.IN_PROGRESS) {
            throw new ObjectStateConflictException(
                    "Upload session is not accepting new parts."
            );
        }

        // Check whether the session has expired.
        if (!session.getExpiresAt().isAfter(Instant.now())) {
            throw new UploadSessionExpiredException(uploadId);
        }

        return session;
    }


    // Retrieve the part numbers successfully recorded for an upload.
    public List<Integer> getUploadedPartNumbers(UUID uploadId) {

        getUploadSession(uploadId);

        return partRepository
                .findAllById_UploadIdOrderById_PartNumberAsc(uploadId)
                .stream()
                .map(UploadPart::getPartNumber)
                .toList();
    }


    // Count successfully recorded parts.
    public long getUploadedPartCount(UUID uploadId) {

        getUploadSession(uploadId);

        return partRepository.countById_UploadId(uploadId);
    }


    // Remove directory information from the client-provided filename.
    private String sanitizeFilename(String filename) {

        if (filename == null || filename.isBlank()) {
            throw new InvalidUploadException(
                    "Filename cannot be empty."
            );
        }

        String normalized = filename.replace('\\', '/');

        String sanitized = normalized.substring(
                normalized.lastIndexOf('/') + 1
        );

        if (sanitized.isBlank() || sanitized.length() > 255) {
            throw new InvalidUploadException(
                    "Invalid filename."
            );
        }

        return sanitized;
    }
}
