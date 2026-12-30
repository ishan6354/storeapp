package com.stranger.application.worker;

// Configuration describing the available storage nodes.
import com.stranger.application.config.StorageNodeProperties;

// Projection containing the information needed to identify
// a corrupted replica without loading an entire entity.
import com.stranger.application.repository.CorruptReplicaProjection;

// Repository used to find corrupted replicas in PostgreSQL.
import com.stranger.application.repository.ObjectChunkReplicaRepository;

// Service responsible for deleting corrupted physical replicas.
import com.stranger.application.service.CorruptReplicaCleanupService;

// Provides the current health information of storage nodes.
import com.stranger.application.service.StorageNodeHealthMonitor;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;


/**
 * Background worker responsible for discovering corrupted replicas
 * and scheduling their physical cleanup.
 *
 * StoreApp stores multiple copies of each logical chunk across
 * different storage nodes.
 *
 * ReplicaVerificationService periodically checks whether those
 * physical copies still contain the correct data.
 *
 * When a replica is found to be corrupted, its database status
 * becomes CORRUPT.
 *
 * This worker periodically finds those corrupted replicas and
 * delegates their cleanup to CorruptReplicaCleanupService.
 *
 * RESPONSIBILITIES
 *
 * 1. Validate the configured cleanup batch size.
 * 2. Find storage nodes that are currently healthy.
 * 3. Retrieve corrupted replicas stored on those nodes.
 * 4. Limit the number of replicas processed in one execution.
 * 5. Delegate each cleanup operation to CorruptReplicaCleanupService.
 * 6. Handle individual failures without stopping the entire batch.
 *
 * IMPORTANT DISTINCTION
 *
 * This worker does not delete physical files itself.
 *
 * CorruptReplicaCleanupService handles:
 * - Acquiring a cleanup lease.
 * - Deleting the physical chunk.
 * - Updating replica metadata.
 * - Releasing the cleanup lease.
 *
 * FAILURE ISOLATION
 *
 * Every replica is processed independently.
 *
 * If cleanup fails for one replica, the worker continues
 * processing the remaining replicas in the batch.
 *
 * SCHEDULING
 *
 * Spring executes cleanupCorruptReplicas() automatically.
 * The execution interval and batch size are configurable
 * through application properties.
 */
@Component
@RequiredArgsConstructor
public class CorruptReplicaCleanupWorker {

    private static final Logger log =
            LoggerFactory.getLogger(CorruptReplicaCleanupWorker.class);


    /*
     * Finds corrupted replica records eligible for cleanup.
     *
     * The repository performs the database query and returns
     * lightweight CorruptReplicaProjection objects.
     */
    private final ObjectChunkReplicaRepository replicaRepository;


    /*
     * Performs the actual physical deletion and metadata update.
     *
     * This worker only discovers candidates; it delegates
     * the cleanup operation to this service.
     */
    private final CorruptReplicaCleanupService cleanupService;


    /*
     * Provides the currently healthy storage nodes.
     *
     * Physical cleanup should not be attempted on an unreachable node.
     */
    private final StorageNodeHealthMonitor healthMonitor;


    /*
     * Maximum number of corrupted replicas processed in one execution.
     *
     * Default value: 50.
     *
     * A bounded batch prevents one scheduled execution from
     * attempting to process an unlimited number of replicas.
     */
    @Value("${storeapp.replica-cleanup.batch-size:50}")
    private int batchSize;


    /**
     * Periodically discovers and cleans corrupted physical replicas.
     *
     * The operation follows these steps:
     *
     * 1. Validate the configured batch size.
     * 2. Retrieve currently healthy storage nodes.
     * 3. Extract their node IDs.
     * 4. Find corrupted replicas eligible for cleanup.
     * 5. Process each candidate independently.
     * 6. Delegate physical cleanup to CorruptReplicaCleanupService.
     *
     * The worker skips the execution when:
     *
     * - The configured batch size is invalid.
     * - No storage nodes are healthy.
     * - No corrupted replicas require cleanup.
     *
     * If an individual cleanup operation fails, the worker
     * logs the failure and continues with the remaining candidates.
     *
     * SCHEDULING:
     *
     * The default fixed delay is 60,000 milliseconds (60 seconds).
     *
     * The delay is measured after the previous execution finishes.
     *
     * @see CorruptReplicaCleanupService
     */
    @Scheduled(
            fixedDelayString = "${storeapp.replica-cleanup.interval-ms:60000}"
    )
    public void cleanupCorruptReplicas() {

        // ============================================================
        // STEP 1: VALIDATE CONFIGURATION
        // ============================================================

        /*
         * The batch size must be positive.
         *
         * A batch size of zero or a negative number would make
         * the database query configuration invalid or useless.
         *
         * Skip this execution rather than running an incorrectly
         * configured cleanup operation.
         */
        if (batchSize < 1) {

            log.error(
                    "Corrupt replica cleanup skipped. "
                            + "Batch size must be positive."
            );

            return;
        }


        // ============================================================
        // STEP 2: FIND HEALTHY STORAGE NODES
        // ============================================================

        /*
         * Retrieve nodes currently reported as healthy
         * by StorageNodeHealthMonitor.
         *
         * The health monitor maintains node availability information
         * using Redis-backed health records.
         */
        List<StorageNodeProperties.Node> healthyNodes =
                healthMonitor.getAvailableNodes();


        /*
         * Physical cleanup cannot be performed reliably
         * when the storage node is unreachable.
         *
         * Skip this execution if there are no healthy nodes.
         * A later scheduled execution can retry the cleanup.
         */
        if (healthyNodes.isEmpty()) {

            log.debug(
                    "Corrupt replica cleanup skipped. "
                            + "No healthy storage nodes."
            );

            return;
        }


        /*
         * The database query needs storage-node IDs rather than
         * complete StorageNode objects.
         *
         * Extract only the identifiers needed by the query.
         */
        List<String> healthyNodeIds = healthyNodes.stream()
                .map(StorageNodeProperties.Node::id)
                .toList();


        // ============================================================
        // STEP 3: FIND CORRUPTED REPLICAS
        // ============================================================

        /*
         * Retrieve a bounded list of corrupted replicas.
         *
         * The repository query receives:
         *
         * - The IDs of currently healthy storage nodes.
         * - The maximum number of candidates to return.
         *
         * Using a projection avoids unnecessarily loading
         * complete entity objects from PostgreSQL.
         */
        List<CorruptReplicaProjection> replicas =
                replicaRepository.findCorruptReplicasForCleanup(
                        healthyNodeIds,
                        batchSize
                );


        /*
         * Nothing needs to be cleaned up during this execution.
         *
         * Return early instead of entering the processing loop.
         */
        if (replicas.isEmpty()) {

            log.debug("No corrupted replicas require cleanup.");

            return;
        }


        log.info(
                "Found {} corrupted replicas eligible for cleanup.",
                replicas.size()
        );


        // ============================================================
        // STEP 4: PROCESS EACH CORRUPTED REPLICA
        // ============================================================

        /*
         * Process every candidate independently.
         *
         * A failure involving one replica must not prevent
         * the worker from attempting to clean the remaining replicas.
         */
        for (CorruptReplicaProjection replica : replicas) {

            try {

                /*
                 * Delegate the actual cleanup operation.
                 *
                 * The cleanup service handles:
                 *
                 * 1. Finding the configured storage node.
                 * 2. Checking node health again.
                 * 3. Acquiring cleanup ownership through a lease.
                 * 4. Deleting the physical chunk.
                 * 5. Updating PostgreSQL.
                 * 6. Releasing the cleanup lease.
                 */
                boolean cleaned =
                        cleanupService.cleanupCorruptReplica(replica);


                // ====================================================
                // STEP 5: HANDLE THE CLEANUP RESULT
                // ====================================================

                if (cleaned) {

                    /*
                     * Physical cleanup and the corresponding
                     * database metadata update both succeeded.
                     */
                    log.info(
                            "Cleaned corrupted replica: object={}, chunk={}, node={}",
                            replica.getObjectId(),
                            replica.getChunkNumber(),
                            replica.getNodeId()
                    );

                } else {

                    /*
                     * The service decided not to complete cleanup.
                     *
                     * Possible reasons include:
                     *
                     * - The node became unhealthy.
                     * - Another coordinator acquired the cleanup lease.
                     * - The metadata transition was rejected.
                     *
                     * This is not necessarily an application error.
                     * A later scheduled execution may retry the operation.
                     */
                    log.debug(
                            "Cleanup skipped for object {}, chunk {}, node {}. "
                                    + "The replica may have been claimed by another coordinator.",
                            replica.getObjectId(),
                            replica.getChunkNumber(),
                            replica.getNodeId()
                    );
                }


            } catch (IOException | RuntimeException exception) {

                /*
                 * ====================================================
                 * FAILURE ISOLATION
                 * ====================================================
                 *
                 * Consider a batch containing 50 corrupted replicas.
                 *
                 * If cleanup of replica 10 fails, the worker should
                 * still attempt replicas 11 through 50.
                 *
                 * Catching the exception inside the loop prevents
                 * one failed cleanup from terminating the entire batch.
                 */
                log.error(
                        "Cleanup failed for object {}, chunk {}, node {}.",
                        replica.getObjectId(),
                        replica.getChunkNumber(),
                        replica.getNodeId(),
                        exception
                );
            }
        }
    }
}