package com.stranger.application.worker;


import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadPartRepository;
import com.stranger.application.repository.UploadSessionRepository;
import com.stranger.application.service.UploadRecoveryService;
import com.stranger.application.service.UploadSessionService;
import com.stranger.application.storage.PartStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Instant;
import java.time.Duration;

import java.util.List;
import java.util.UUID;

@Component
public class UploadCleanupWorker {

    private static final Logger log =
            LoggerFactory.getLogger(UploadCleanupWorker.class);

    private final UploadSessionRepository sessionRepository;
    private final UploadPartRepository partRepository;
    private final StoredObjectRepository objectRepository;

    private final UploadSessionService sessionService;
    private final PartStorageService partStorageService;

    private final long abortedRetentionDays;
    private final long completedRetentionDays;

    private final UploadRecoveryService uploadRecoveryService;


    public UploadCleanupWorker(
            UploadSessionRepository sessionRepository,
            UploadPartRepository partRepository,
            StoredObjectRepository objectRepository,
            UploadSessionService sessionService,
            PartStorageService partStorageService,
            UploadRecoveryService uploadRecoveryService,

            @Value("${stoeapp.upload.aborted-retention-days:7}")
            long abortedRetentionDays,

            @Value("${storeapp.upload.completed-session-retention-days:30}")
            long completedRetentionDays
    ) {

        this.sessionRepository = sessionRepository;
        this.partRepository = partRepository;
        this.objectRepository = objectRepository;

        this.sessionService = sessionService;
        this.partStorageService = partStorageService;

        this.abortedRetentionDays = abortedRetentionDays;
        this.completedRetentionDays = completedRetentionDays;
        this.uploadRecoveryService = uploadRecoveryService;
    }


    // Spring executes this method automatically after each fixed delay.
    @Scheduled(fixedDelayString =
            "${storix.upload.cleanup-interval-ms:60000}")
    public void cleanup() {

        Instant now = Instant.now();

        log.info("Starting upload cleanup cycle.");

        // First, expire sessions whose TTL has elapsed.
        expireSessions(now);

        // Next, remove temporary files and part metadata
        // belonging to terminal upload sessions.
        cleanupTerminalSessions();

        // Remove old aborted and expired upload records.
        purgeOldAbortedSessions(now);

        // Remove old completed upload-session history.
        purgeOldCompletedSessions(now);

        log.info("Upload cleanup cycle finished.");
    }


    private void expireSessions(Instant now) {

        // Find sessions whose expiration time has passed.
        List<UploadSession> expiredCandidates =
                sessionRepository.findAllByStatusAndExpiresAtBefore(
                        UploadStatus.IN_PROGRESS,
                        now
                );

        for (UploadSession session : expiredCandidates) {

            try {

                // Recheck expiration and change its state transactionally.
                boolean expired = sessionService.expireIfDue(
                        session.getId(),
                        now
                );

                if (expired) {
                    log.info(
                            "Upload session expired: {}",
                            session.getId()
                    );
                }

            } catch (Exception exception) {

                // One failed session must not prevent other sessions
                // from being processed.
                log.error(
                        "Failed to expire upload session: {}",
                        session.getId(),
                        exception
                );
            }
        }
    }


    private void cleanupTerminalSessions() {

        // Completed sessions also need temporary-file cleanup because
        // their earlier cleanup operation may have failed.
        List<UploadSession> terminalSessions =
                sessionRepository.findAllByStatusIn(
                        List.of(
                                UploadStatus.ABORTED,
                                UploadStatus.EXPIRED,
                                UploadStatus.COMPLETED
                        )
                );

        for (UploadSession session : terminalSessions) {

            cleanupTemporaryData(session);
        }
    }


    private boolean cleanupTemporaryData(UploadSession session) {

        UUID uploadId = session.getId();

        try {

            // Delete all temporary chunk files from disk.
            partStorageService.deleteUpload(uploadId);

            // Delete their corresponding PostgreSQL records.
            partRepository.deleteAllById_UploadId(uploadId);

            log.info(
                    "Temporary data cleaned for upload: {}",
                    uploadId
            );

            return true;

        } catch (IOException | RuntimeException exception) {

            // Preserve the database records so cleanup can be retried.
            log.error(
                    "Failed to clean temporary data for upload: {}",
                    uploadId,
                    exception
            );

            return false;
        }
    }


    private void purgeOldAbortedSessions(Instant now) {

        // Calculate the retention cutoff.
        Instant cutoff = now.minus(
                Duration.ofDays(abortedRetentionDays)
        );

        // Find aborted and expired sessions older than the cutoff.
        List<UploadSession> oldSessions =
                sessionRepository.findAllByStatusInAndUpdatedAtBefore(
                        List.of(
                                UploadStatus.ABORTED,
                                UploadStatus.EXPIRED
                        ),
                        cutoff
                );

        for (UploadSession session : oldSessions) {

            // Never remove metadata unless physical cleanup succeeds.
            if (!cleanupTemporaryData(session)) {
                continue;
            }

            try {

                // Delete the failed object.
                // The upload_session and upload_parts records are
                // removed through their foreign-key cascade rules.
                objectRepository.deleteById(session.getObjectId());

                log.info(
                        "Expired object metadata removed: {}",
                        session.getObjectId()
                );

            } catch (RuntimeException exception) {

                log.error(
                        "Failed to purge expired object: {}",
                        session.getObjectId(),
                        exception
                );
            }
        }
    }


    private void purgeOldCompletedSessions(Instant now) {

        // Calculate the retention cutoff for completed upload history.
        Instant cutoff = now.minus(
                Duration.ofDays(completedRetentionDays)
        );

        List<UploadSession> oldSessions =
                sessionRepository.findAllByStatusInAndUpdatedAtBefore(
                        List.of(UploadStatus.COMPLETED),
                        cutoff
                );

        for (UploadSession session : oldSessions) {

            // Keep the actual object, but remove temporary upload data.
            if (!cleanupTemporaryData(session)) {
                continue;
            }

            try {

                // Delete only the upload history.
                // The completed object remains untouched.
                sessionRepository.deleteById(session.getId());

                log.info(
                        "Completed upload history removed: {}",
                        session.getId()
                );

            } catch (RuntimeException exception) {

                log.error(
                        "Failed to remove completed upload history: {}",
                        session.getId(),
                        exception
                );
            }
        }
    }

    @Scheduled(fixedDelayString =
            "${storapp.upload.reconciliation-interval-ms:300000}")
    public void reconcileInProgressUploads() {

        // Find sessions that may contain inconsistent part data.
        List<UploadSession> sessions =
                sessionRepository.findAllByStatus(
                        UploadStatus.IN_PROGRESS
                );

        for (UploadSession session : sessions) {

            try {

                // Compare filesystem chunks against PostgreSQL records
                // and remove inconsistencies.
                sessionService.reconcileParts(session.getId());

            } catch (Exception exception) {

                // A single failed session must not stop reconciliation
                // of other upload sessions.
                log.error(
                        "Failed to reconcile upload session: {}",
                        session.getId(),
                        exception
                );
            }
        }
    }
    @Scheduled(fixedDelayString =
            "${storeapp.upload.completion-recovery-interval-ms:60000}")
    public void recoverInterruptedCompletions() {

        Instant now = Instant.now();

        // Find completion sessions whose leases have expired.
        List<UploadSession> candidates =
                sessionRepository.findAllByStatusAndCompletionLeaseUntilBefore(
                        UploadStatus.COMPLETING,
                        now
                );

        for (UploadSession session : candidates) {

            try {

                // Recheck the lease under an exclusive database lock.
                boolean recovered =
                        uploadRecoveryService.recoverExpiredCompletion(
                                session.getId(),
                                now
                        );

                if (recovered) {

                    log.info(
                            "Recovered interrupted upload completion: {}",
                            session.getId()
                    );
                }

            } catch (Exception exception) {

                // Continue processing other sessions if one recovery fails.
                log.error(
                        "Failed to recover completion for upload: {}",
                        session.getId(),
                        exception
                );
            }
        }
    }


}
