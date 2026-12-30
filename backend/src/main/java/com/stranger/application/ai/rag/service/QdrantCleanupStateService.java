package com.stranger.application.ai.rag.service;

import com.stranger.application.ai.rag.domain.DocumentIndexVersion;
import com.stranger.application.ai.rag.repository.DocumentIndexVersionRepository;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Manages Qdrant cleanup task ownership and state transitions.
 *
 * Each method runs inside its own short database transaction.
 * No HTTP requests are performed by this class.
 */
@Service
@RequiredArgsConstructor
public class QdrantCleanupStateService {

    private final DocumentIndexVersionRepository repository;

    /**
     * Claim available tasks using PostgreSQL row locks.
     */
    @Transactional
    public List<QdrantCleanupTask> claimAvailable(
            int batchSize,
            Duration leaseDuration
    ) {

        if (batchSize <= 0 || leaseDuration.isZero()
                || leaseDuration.isNegative()) {
            throw new IllegalArgumentException(
                    "Invalid cleanup batch size or lease duration."
            );
        }

        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);

        List<DocumentIndexVersion> candidates =
                repository.findQdrantCleanupCandidatesForUpdate(
                        now,
                        batchSize
                );

        List<QdrantCleanupTask> tasks = new ArrayList<>();

        for (DocumentIndexVersion version : candidates) {

            UUID leaseToken = UUID.randomUUID();

            version.claimQdrantCleanup(
                    leaseToken,
                    now,
                    now.plus(leaseDuration)
            );

            tasks.add(new QdrantCleanupTask(
                    version.getId(),
                    version.getOwnerId(),
                    version.getObjectId(),
                    version.getSourceType().toExternalValue(),
                    leaseToken,
                    version.getQdrantCleanupAttemptCount()
            ));
        }

        repository.flush();

        return List.copyOf(tasks);
    }

    /**
     * Mark cleanup completed, provided this worker still owns
     * the lease.
     */
    @Transactional
    public boolean markCompleted(QdrantCleanupTask task) {

        DocumentIndexVersion version =
                repository.findByIdForUpdate(task.indexVersionId())
                        .orElse(null);

        if (version == null) {
            return false;
        }

        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);

        if (!version.ownsQdrantCleanupLease(
                task.leaseToken(),
                now
        )) {
            return false;
        }

        version.completeQdrantCleanup(
                task.leaseToken(),
                now
        );

        repository.flush();

        return true;
    }

    /**
     * Reschedule failed work using bounded retry timing
     * calculated by the worker.
     */
    @Transactional
    public boolean scheduleRetry(
            QdrantCleanupTask task,
            Duration retryDelay,
            String errorMessage
    ) {

        if (retryDelay.isNegative()) {
            throw new IllegalArgumentException(
                    "Retry delay cannot be negative."
            );
        }

        DocumentIndexVersion version =
                repository.findByIdForUpdate(task.indexVersionId())
                        .orElse(null);

        if (version == null) {
            return false;
        }

        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);

        if (!version.ownsQdrantCleanupLease(
                task.leaseToken(),
                now
        )) {
            return false;
        }

        version.retryQdrantCleanup(
                task.leaseToken(),
                now,
                now.plus(retryDelay),
                errorMessage
        );

        repository.flush();

        return true;
    }
}