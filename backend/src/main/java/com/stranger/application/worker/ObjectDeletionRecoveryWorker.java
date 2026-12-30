package com.stranger.application.worker;

// Finds objects whose deletion operations were abandoned.
import com.stranger.application.repository.StoredObjectRepository;

// Reuses the application's normal object deletion workflow.
import com.stranger.application.service.ObjectService;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.UUID;


/**
 * Automatically recovers object deletions that did not finish successfully.
 *
 * WHY THIS WORKER EXISTS
 *
 * Deleting an object involves several operations:
 *
 * 1. Acquiring a deletion lease.
 * 2. Deleting physical data from storage nodes.
 * 3. Removing the object's PostgreSQL metadata.
 *
 * An application crash, database failure or storage-node failure
 * could interrupt this process.
 *
 * The object might therefore remain in the DELETING state even
 * though its original deletion coordinator is no longer running.
 *
 * This worker periodically searches for such objects and retries
 * their deletion.
 *
 *
 * HOW RECOVERY WORKS
 *
 * 1. Spring automatically invokes recoverAbandonedDeletions()
 *    at the configured interval.
 *
 * 2. The repository finds objects whose previous deletion leases
 *    are absent or expired.
 *
 * 3. Objects with active replica operations are excluded.
 *
 * 4. The worker processes the returned object IDs independently.
 *
 * 5. ObjectService.delete() executes the normal deletion workflow.
 *
 *
 * IMPORTANT DESIGN DECISION
 *
 * This worker does not implement another deletion process.
 *
 * It reuses ObjectService.delete() so that normal deletions
 * and recovery deletions follow the same rules for:
 *
 * - Acquiring a deletion lease.
 * - Renewing the lease.
 * - Deleting physical data.
 * - Removing PostgreSQL metadata.
 * - Releasing the lease.
 *
 *
 * FAILURE ISOLATION
 *
 * If recovery of one object fails, the worker logs the failure
 * and continues with the remaining objects.
 *
 * The failed object can be considered again during a later cycle.
 */
@Component
@RequiredArgsConstructor
public class ObjectDeletionRecoveryWorker {

    private static final Logger log =
            LoggerFactory.getLogger(ObjectDeletionRecoveryWorker.class);


    /*
     * Provides database queries for finding abandoned deletions.
     *
     * The repository query filters out objects that still have
     * valid deletion or replica-operation leases.
     */
    private final StoredObjectRepository objectRepository;


    /*
     * Reuses the normal deletion workflow.
     *
     * This ensures recovery deletions follow the same safety
     * and consistency rules as ordinary deletion requests.
     */
    private final ObjectService objectService;


    /*
     * Maximum number of abandoned deletions to process
     * during one scheduled execution.
     *
     * Configurable through application properties.
     *
     * Default: 50 objects per execution.
     */
    @Value("${storeapp.deletion.recovery-batch-size:50}")
    private int batchSize;


    // ============================================================
    // SCHEDULED DELETION RECOVERY
    // ============================================================

    /**
     * Finds and retries abandoned object deletions.
     *
     * Spring invokes this method automatically according to
     * the configured fixed-delay interval.
     *
     * DEFAULT SCHEDULE
     *
     * 60,000 milliseconds = 60 seconds.
     *
     * With fixedDelay, Spring waits for the previous execution
     * to finish before starting the next execution after the
     * configured delay.
     *
     * PROCESS
     *
     * 1. Validate the configured batch size.
     * 2. Retrieve eligible object IDs from PostgreSQL.
     * 3. Return immediately if no objects need recovery.
     * 4. Attempt deletion of every candidate independently.
     * 5. Log failures without stopping the remaining attempts.
     */
    @Scheduled(
            fixedDelayString = "${storeapp.deletion.recovery-interval-ms:60000}"
    )
    public void recoverAbandonedDeletions() {

        /*
         * STEP 1: Validate the batch size.
         *
         * A batch size below 1 is invalid because the worker
         * would not be able to process any candidates.
         *
         * Skip this execution rather than querying PostgreSQL
         * with an invalid configuration.
         */
        if (batchSize < 1) {

            log.error(
                    "Deletion recovery skipped. Batch size must be positive."
            );

            return;
        }


        /*
         * STEP 2: Find abandoned deletion candidates.
         *
         * The repository query selects objects that:
         *
         * - Are currently in the DELETING state.
         * - Have no deletion lease or an expired deletion lease.
         * - Have no active repair, verification or cleanup leases.
         *
         * The query also limits the result to batchSize objects.
         */
        List<UUID> objectIds =
                objectRepository.findExpiredDeletionCandidates(batchSize);


        /*
         * STEP 3: Avoid unnecessary processing when there is
         * nothing to recover.
         */
        if (objectIds.isEmpty()) {

            log.debug("No abandoned object deletions found.");

            return;
        }


        log.info(
                "Found {} objects requiring deletion recovery.",
                objectIds.size()
        );


        /*
         * STEP 4: Process each object independently.
         *
         * A failure involving one object must not prevent
         * the worker from attempting recovery of other objects.
         */
        for (UUID objectId : objectIds) {

            try {

                /*
                 * Execute the normal deletion workflow.
                 *
                 * ObjectService handles:
                 *
                 * - Acquiring a fresh deletion lease.
                 * - Starting lease renewal.
                 * - Removing physical data.
                 * - Verifying lease ownership.
                 * - Removing PostgreSQL metadata.
                 *
                 * If another coordinator has already acquired
                 * the lease, the normal deletion workflow handles
                 * that conflict.
                 */
                objectService.deleteForRecovery(objectId);


                log.info(
                        "Successfully recovered deletion of object {}.",
                        objectId
                );

            } catch (IOException | RuntimeException exception) {

                /*
                 * STEP 5: Isolate the failure.
                 *
                 * Do not terminate the entire recovery cycle.
                 *
                 * The failed object remains available for another
                 * recovery attempt once its blocking condition
                 * has been resolved.
                 */
                log.error(
                        "Unable to recover deletion of object {}.",
                        objectId,
                        exception
                );
            }
        }
    }
}