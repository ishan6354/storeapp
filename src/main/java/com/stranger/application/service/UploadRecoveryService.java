package com.stranger.application.service;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;
import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadSessionRepository;
import com.stranger.application.storage.LocalObjectStorageService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Service
public class UploadRecoveryService {

    private final UploadSessionRepository sessionRepository;
    private final StoredObjectRepository objectRepository;
    private final LocalObjectStorageService storageService;


    public UploadRecoveryService(
            UploadSessionRepository sessionRepository,
            StoredObjectRepository objectRepository,
            LocalObjectStorageService storageService
    ) {

        this.sessionRepository = sessionRepository;
        this.objectRepository = objectRepository;
        this.storageService = storageService;
    }


    @Transactional(rollbackFor = IOException.class)
    public boolean recoverExpiredCompletion(
            UUID uploadId,
            Instant currentTime
    ) throws IOException {

        // Acquire an exclusive lock on the upload session.
        Optional<UploadSession> optionalSession =
                sessionRepository.findForCompletion(uploadId);

        // The session might have been removed by another operation.
        if (optionalSession.isEmpty()) {
            return false;
        }

        UploadSession session = optionalSession.get();

        // Verify that the session is still being completed.
        if (session.getStatus() != UploadStatus.COMPLETING) {
            return false;
        }

        // Check the current lease after acquiring the lock.
        Instant leaseUntil = session.getCompletionLeaseUntil();

        if (leaseUntil == null || leaseUntil.isAfter(currentTime)) {
            return false;
        }

        // Retrieve the associated object.
        StoredObject object = objectRepository
                .findById(session.getObjectId())
                .orElseThrow(
                        () -> new ObjectNotFoundException(session.getObjectId())
                );

        // Never delete a completed object during recovery.
        if (object.getStatus() != ObjectStatus.UPLOADING) {
            return false;
        }

        // Remove the incomplete final object.
        // deleteIfExists() makes this safe to retry.
        storageService.delete(object.getId());

        // Return the session to IN_PROGRESS.
        // Its original temporary chunks are still available.
        session.markInProgress();

        sessionRepository.saveAndFlush(session);

        return true;
    }
}
