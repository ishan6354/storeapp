package com.stranger.application.worker;

import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;
import com.stranger.application.repository.UploadSessionRepository;
import com.stranger.application.service.ObjectService;
import com.stranger.application.service.UploadCleanupService;
import com.stranger.application.service.UploadRecoveryService;
import com.stranger.application.service.UploadSessionService;

import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

@Component
@RequiredArgsConstructor
public class UploadCleanupWorker {

    private static final Logger log =
            LoggerFactory.getLogger(UploadCleanupWorker.class);

    private final UploadSessionRepository sessionRepository;

    private final UploadSessionService sessionService;

    private final UploadRecoveryService uploadRecoveryService;

    private final UploadCleanupService uploadCleanupService;

    private final ObjectService objectService;

    @Value("${storeapp.upload.aborted-retention-days:7}")
    private final long abortedRetentionDays;

    @Value("${storeapp.upload.completed-session-retention-days:30}")
    private final long completedRetentionDays;

    // Run the main upload cleanup cycle periodically.
    @Scheduled(fixedDelayString =
            "${storeapp.upload.cleanup-interval-ms:60000}")
    public void cleanup() {

        Instant now = Instant.now();

        log.info("Starting upload cleanup cycle.");

        // Expire upload sessions whose TTL has elapsed.
        expireSessions(now);

        // Remove temporary files and metadata from terminal sessions.
        cleanupTerminalSessions();

        // Permanently remove old aborted and expired sessions.
        purgeOldAbortedSessions(now);

        // Remove old completed upload history.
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

                // Recheck expiration and change the state transactionally.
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

                // A failure for one session must not stop other sessions.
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

                // First remove temporary upload files and part metadata.
                uploadCleanupService.cleanupTerminalSession(
                        session.getId()
                );

                // Aborted and expired uploads may have distributed chunks
                // left behind by an unsuccessful completion attempt.
                if (session.getStatus() == UploadStatus.ABORTED
                        || session.getStatus() == UploadStatus.EXPIRED) {

                    // Initiate coordinated physical deletion.
                    // Failed deletion can be retried by ObjectDeletionRecoveryWorker.
                    objectService.deleteForRecovery(session.getObjectId());
                }

            } catch (Exception exception) {

                // Failed cleanup or deletion can be retried during the next cycle.
                log.error(
                        "Failed to clean upload session: {}",
                        session.getId(),
                        exception
                );
            }
        }
    }


    private void purgeOldAbortedSessions(Instant now) {

        // Calculate when an aborted or expired session becomes eligible
        // for permanent deletion.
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

                // Recheck the session status and retention period
                // while holding the database lock.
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

        // Calculate when completed upload history becomes eligible
        // for permanent removal.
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

                // Remove only the upload history.
                // The actual stored object remains untouched.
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


    // Periodically reconcile PostgreSQL part records with filesystem data.
    @Scheduled(fixedDelayString =
            "${storeapp.upload.reconciliation-interval-ms:300000}")
    public void reconcileInProgressUploads() {

        // Find all uploads that are still accepting parts.
        List<UploadSession> sessions =
                sessionRepository.findAllByStatus(
                        UploadStatus.IN_PROGRESS
                );

        for (UploadSession session : sessions) {

            try {

                // Compare stored filesystem chunks against PostgreSQL
                // metadata and remove inconsistent data.
                sessionService.reconcileParts(session.getId());

            } catch (Exception exception) {

                // Continue processing other uploads if one fails.
                log.error(
                        "Failed to reconcile upload session: {}",
                        session.getId(),
                        exception
                );
            }
        }
    }


    // Recover uploads whose completion process was interrupted.
    @Scheduled(fixedDelayString =
            "${storeapp.upload.completion-recovery-interval-ms:60000}")
    public void recoverInterruptedCompletions() {

        Instant now = Instant.now();

        // Find COMPLETING sessions whose completion leases have expired.
        List<UploadSession> candidates =
                sessionRepository.findAllByStatusAndCompletionLeaseUntilBefore(
                        UploadStatus.COMPLETING,
                        now
                );

        for (UploadSession session : candidates) {

            try {

                // Recheck lease ownership and expiration under a database lock.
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

                // A failed recovery must not block other candidates.
                log.error(
                        "Failed to recover completion for upload: {}",
                        session.getId(),
                        exception
                );
            }
        }
    }
}