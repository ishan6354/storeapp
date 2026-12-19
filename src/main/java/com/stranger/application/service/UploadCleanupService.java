package com.stranger.application.service;

import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadPartRepository;
import com.stranger.application.repository.UploadSessionRepository;
import com.stranger.application.storage.PartStorageService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

@Service
public class UploadCleanupService {

    private static final Set<UploadStatus> TERMINAL_STATUSES = Set.of(
            UploadStatus.ABORTED,
            UploadStatus.EXPIRED,
            UploadStatus.COMPLETED
    );

    private final UploadSessionRepository sessionRepository;
    private final UploadPartRepository partRepository;
    private final StoredObjectRepository objectRepository;

    private final PartStorageService partStorageService;


    public UploadCleanupService(
            UploadSessionRepository sessionRepository,
            UploadPartRepository partRepository,
            StoredObjectRepository objectRepository,
            PartStorageService partStorageService
    ) {

        this.sessionRepository = sessionRepository;
        this.partRepository = partRepository;
        this.objectRepository = objectRepository;
        this.partStorageService = partStorageService;
    }


    // Clean temporary files belonging to a terminal upload session.
    @Transactional(rollbackFor = IOException.class)
    public boolean cleanupTerminalSession(UUID uploadId)
            throws IOException {

        // Acquire an exclusive lock on the session.
        UploadSession session = sessionRepository
                .findForCompletion(uploadId)
                .orElse(null);

        // The session may already have been deleted.
        if (session == null) {
            return false;
        }

        // Only completed, aborted or expired sessions can be cleaned.
        if (!TERMINAL_STATUSES.contains(session.getStatus())) {
            return false;
        }

        // Delete the temporary files from the filesystem.
        partStorageService.deleteUpload(uploadId);

        // Remove the corresponding part metadata from PostgreSQL.
        partRepository.deleteAllById_UploadId(uploadId);

        return true;
    }


    // Permanently remove an old aborted or expired upload.
    @Transactional(rollbackFor = IOException.class)
    public boolean purgeAbortedSession(
            UUID uploadId,
            Instant cutoff
    ) throws IOException {

        // Lock the session before checking its current state.
        UploadSession session = sessionRepository
                .findForCompletion(uploadId)
                .orElse(null);

        if (session == null) {
            return false;
        }

        // Only aborted and expired sessions can be permanently purged.
        if (session.getStatus() != UploadStatus.ABORTED
                && session.getStatus() != UploadStatus.EXPIRED) {
            return false;
        }

        // Recheck the retention period using the current database state.
        if (!session.getUpdatedAt().isBefore(cutoff)) {
            return false;
        }

        // Remove physical temporary data first.
        partStorageService.deleteUpload(uploadId);

        // Remove individual chunk metadata.
        partRepository.deleteAllById_UploadId(uploadId);

        // Delete the failed object.
        // Its upload session is removed through ON DELETE CASCADE.
        objectRepository.deleteById(session.getObjectId());

        return true;
    }


    // Remove old completed upload history without deleting the object.
    @Transactional(rollbackFor = IOException.class)
    public boolean purgeCompletedSession(
            UUID uploadId,
            Instant cutoff
    ) throws IOException {

        UploadSession session = sessionRepository
                .findForCompletion(uploadId)
                .orElse(null);

        if (session == null) {
            return false;
        }

        if (session.getStatus() != UploadStatus.COMPLETED) {
            return false;
        }

        if (!session.getUpdatedAt().isBefore(cutoff)) {
            return false;
        }

        // Remove any leftover temporary chunks.
        partStorageService.deleteUpload(uploadId);

        // Remove temporary part metadata.
        partRepository.deleteAllById_UploadId(uploadId);

        // Delete only the upload history.
        // The completed StoredObject remains in PostgreSQL.
        sessionRepository.delete(session);

        return true;
    }
}
