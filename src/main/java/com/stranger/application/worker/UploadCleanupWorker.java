package com.stranger.application.worker;


import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadPartRepository;
import com.stranger.application.repository.UploadSessionRepository;
import com.stranger.application.service.UploadCleanupService;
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
    private final UploadCleanupService uploadCleanupService;


    public UploadCleanupWorker(
            UploadSessionRepository sessionRepository,
            UploadPartRepository partRepository,
            StoredObjectRepository objectRepository,
            UploadSessionService sessionService,
            PartStorageService partStorageService,
            UploadRecoveryService uploadRecoveryService,
            UploadCleanupService uploadCleanupService,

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
        this.uploadCleanupService = uploadCleanupService;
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

        // Find sessions whose temporary data may still exist.
        List<UploadSession> terminalSessions =
                sessionRepository.findAllByStatusIn(
                        List.of(
                                UploadStatus.ABORTED,
                                UploadStatus.EXPIRED,
                                UploadStatus.COMPLETED
                        )
                );

        for (UploadSession session : terminalSessions) {

            try {

                // The cleanup service acquires the database lock
                // and rechecks the session status before deleting.
                uploadCleanupService.cleanupTerminalSession(
                        session.getId()
                );

            } catch (Exception exception) {

                log.error(
                        "Failed to clean upload session: {}",
                        session.getId(),
                        exception
                );
            }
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

        Instant cutoff = now.minus(
                Duration.ofDays(abortedRetentionDays)
        );

        List<UploadSession> oldSessions =
                sessionRepository.findAllByStatusInAndUpdatedAtBefore(
                        List.of(
                                UploadStatus.ABORTED,
                                UploadStatus.EXPIRED
                        ),
                        cutoff
                );

        for (UploadSession session : oldSessions) {

            try {

                // The cleanup service rechecks the status and retention
                // period while holding an exclusive database lock.
                uploadCleanupService.purgeAbortedSession(
                        session.getId(),
                        cutoff
                );

            } catch (Exception exception) {

                log.error(
                        "Failed to purge upload session: {}",
                        session.getId(),
                        exception
                );
            }
        }
    }

    private void purgeOldCompletedSessions(Instant now) {

        Instant cutoff = now.minus(
                Duration.ofDays(completedRetentionDays)
        );

        List<UploadSession> oldSessions =
                sessionRepository.findAllByStatusInAndUpdatedAtBefore(
                        List.of(UploadStatus.COMPLETED),
                        cutoff
                );

        for (UploadSession session : oldSessions) {

            try {

                uploadCleanupService.purgeCompletedSession(
                        session.getId(),
                        cutoff
                );

            } catch (Exception exception) {

                log.error(
                        "Failed to purge completed upload history: {}",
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
