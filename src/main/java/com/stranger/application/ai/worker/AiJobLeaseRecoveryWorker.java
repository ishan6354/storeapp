package com.stranger.application.ai.worker;

import com.stranger.application.ai.service.AiJobService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;


/**
 * Scheduled worker responsible for recovering abandoned AI jobs.
 *
 * This worker handles jobs that remain RUNNING after their
 * processing worker crashes or loses its lease.
 *
 * It does not execute AI inference.
 *
 * It delegates all database operations and lifecycle transitions
 * to AiJobService.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(
        prefix = "storeapp.ai.jobs.recovery",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true
)
public class AiJobLeaseRecoveryWorker {

    private final AiJobService aiJobService;

    /**
     * Maximum number of expired jobs recovered in one batch.
     */
    @Value("${storeapp.ai.jobs.recovery.batch-size:50}")
    private int batchSize;


    /**
     * Periodically checks for expired AI job leases.
     *
     * The default interval is 10 seconds.
     *
     * Uses the regular task scheduler rather than the dedicated
     * VLM scheduler so recovery cannot block model inference.
     */
    @Scheduled(
            fixedDelayString =
                    "${storeapp.ai.jobs.recovery.poll-delay-ms:10000}",
            scheduler = "taskScheduler"
    )
    public void recoverExpiredJobs() {

        try {

            int recoveredRunningCount =
                    aiJobService.recoverExpiredRunningJobs(batchSize);

            int recoveredCancellationCount =
                    aiJobService.recoverExpiredCancellations(batchSize);

            if (recoveredRunningCount > 0) {

                log.warn(
                        "AI job recovery completed. Recovered {} abandoned running jobs.",
                        recoveredRunningCount
                );
            }

            if (recoveredCancellationCount > 0) {

                log.warn(
                        "AI cancellation recovery completed. Finalized {} expired cancellations.",
                        recoveredCancellationCount
                );
            }

        } catch (Exception exception) {

            /*
             * A recovery failure must not stop future scheduled runs.
             */
            log.error(
                    "Unexpected error during AI job lease recovery.",
                    exception
            );
        }
    }
}