package com.stranger.application.ai.rag.service;

import com.stranger.application.ai.rag.client.RagClient;

import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Processes durable Qdrant cleanup tasks.
 *
 * Multiple StoreApp coordinators can run this worker safely
 * because PostgreSQL distributes tasks using SKIP LOCKED.
 */
@Slf4j
@Component
@ConditionalOnProperty(
        prefix = "storeapp.rag.cleanup",
        name = "enabled",
        havingValue = "true"
)
public class QdrantCleanupWorker {

    private final QdrantCleanupStateService stateService;
    private final RagClient ragClient;

    private final int batchSize;
    private final Duration leaseDuration;

    private final long retryBaseSeconds;
    private final long retryMaximumSeconds;

    public QdrantCleanupWorker(
            QdrantCleanupStateService stateService,
            RagClient ragClient,

            @Value("${storeapp.rag.cleanup.batch-size:20}")
            int batchSize,

            @Value("${storeapp.rag.cleanup.lease-seconds:120}")
            long leaseSeconds,

            @Value("${storeapp.rag.cleanup.retry-base-seconds:10}")
            long retryBaseSeconds,

            @Value("${storeapp.rag.cleanup.retry-max-seconds:3600}")
            long retryMaximumSeconds
    ) {

        this.stateService = stateService;
        this.ragClient = ragClient;

        this.batchSize = batchSize;
        this.leaseDuration = Duration.ofSeconds(leaseSeconds);

        this.retryBaseSeconds = retryBaseSeconds;
        this.retryMaximumSeconds = retryMaximumSeconds;



        if (batchSize <= 0
                || leaseSeconds <= 0
                || retryBaseSeconds <= 0
                || retryMaximumSeconds <= 0) {
            throw new IllegalArgumentException(
                    "Invalid Qdrant cleanup worker configuration."
            );
        }
    }

    /**
     * Poll the cleanup queue.
     *
     * The fixed delay starts after the previous execution finishes.
     */
    @Scheduled(
            fixedDelayString =
                    "${storeapp.rag.cleanup.interval-ms:10000}",
            scheduler = "taskScheduler"
    )
    public void processAvailableTasks() {

        if (!ragClient.isConfigured()) {
            log.debug(
                    "Skipping Qdrant cleanup because the RAG client is not configured."
            );
            return;
        }

        // Claim each task immediately before processing it.
        // This prevents later tasks from losing their leases
        // while waiting behind earlier HTTP requests.

        for (int i = 0; i < batchSize; i++) {

            List<QdrantCleanupTask> tasks;

            try {

                tasks = stateService.claimAvailable(
                        1,
                        leaseDuration
                );

            } catch (RuntimeException exception) {

                log.error(
                        "Unable to claim Qdrant cleanup task.",
                        exception
                );

                return;
            }

            if (tasks.isEmpty()) {
                return;
            }

            processTask(tasks.get(0));
        }
    }

    private void processTask(QdrantCleanupTask task) {

        try {

            int deletedPoints = ragClient.deleteIndexVersion(
                    task.ownerId(),
                    task.objectId(),
                    task.indexVersionId(),
                    task.sourceType()
            );

            boolean completed =
                    stateService.markCompleted(task);

            if (completed) {

                log.info(
                        "Qdrant cleanup completed. Version: {}, deleted points: {}",
                        task.indexVersionId(),
                        deletedPoints
                );

            } else {

                log.warn(
                        "Qdrant deletion succeeded, but cleanup lease was lost. "
                                + "Version: {}",
                        task.indexVersionId()
                );
            }

        } catch (RuntimeException exception) {

            Duration delay = calculateRetryDelay(
                    task.attemptCount()
            );

            try {

                boolean scheduled = stateService.scheduleRetry(
                        task,
                        delay,
                        exception.getMessage()
                );

                if (scheduled) {

                    log.warn(
                            "Qdrant cleanup failed. Version: {}. "
                                    + "Retry scheduled after {} seconds.",
                            task.indexVersionId(),
                            delay.toSeconds(),
                            exception
                    );

                } else {

                    log.warn(
                            "Qdrant cleanup failed after its lease expired. "
                                    + "Version will be reclaimed: {}",
                            task.indexVersionId()
                    );
                }

            } catch (RuntimeException retryException) {

                log.error(
                        "Unable to schedule Qdrant cleanup retry. "
                                + "The expired lease will allow recovery. "
                                + "Version: {}",
                        task.indexVersionId(),
                        retryException
                );
            }
        }
    }

    /**
     * Exponential backoff with a maximum delay.
     *
     * Attempt 1: 10 seconds
     * Attempt 2: 20 seconds
     * Attempt 3: 40 seconds
     * ...
     * Maximum: configured retry maximum.
     */
    /**
     * Exponential backoff with overflow protection and a maximum delay.
     *
     * The delay doubles after every failed attempt until it reaches
     * retryMaximumSeconds.
     *
     * Multiplication is avoided when doubling would exceed the maximum.
     */
    private Duration calculateRetryDelay(int attemptCount) {

        long delay = Math.min(
                retryBaseSeconds,
                retryMaximumSeconds
        );

        // At most 63 iterations are needed for a positive long.
        int doublings = Math.min(
                Math.max(attemptCount - 1, 0),
                63
        );

        for (int i = 0; i < doublings; i++) {

            if (delay >= retryMaximumSeconds) {
                break;
            }

            // Check before multiplication to prevent overflow.
            if (delay > retryMaximumSeconds / 2) {
                delay = retryMaximumSeconds;
            } else {
                delay *= 2;
            }
        }

        return Duration.ofSeconds(delay);
    }
}