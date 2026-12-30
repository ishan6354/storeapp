package com.stranger.application.worker;

// Provides information about configured storage nodes
// and the required replication factor.
import com.stranger.application.config.StorageNodeProperties;

// Projection containing information about an over-replicated chunk.
import com.stranger.application.repository.OverReplicatedChunkProjection;

// Repository used to find chunks with too many healthy replicas.
import com.stranger.application.repository.ObjectChunkReplicaRepository;

// Service responsible for safely deleting unnecessary replicas.
import com.stranger.application.service.ExcessReplicaCleanupService;

// Provides the current health status of storage nodes.
import com.stranger.application.service.StorageNodeHealthMonitor;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;


/**
 * Background worker responsible for discovering over-replicated chunks.
 *
 * Every logical chunk in StoreApp should have a specific number
 * of physical replicas, determined by the configured replication factor.
 *
 * For example:
 *
 *     Replication factor = 2
 *
 *     Chunk 1:
 *       storage-node-1 -> AVAILABLE
 *       storage-node-2 -> AVAILABLE
 *       storage-node-3 -> AVAILABLE
 *
 *     The chunk currently has three healthy replicas,
 *     even though only two are required.
 *
 * This worker periodically searches PostgreSQL for chunks
 * that may have more healthy replicas than necessary.
 *
 * MAIN RESPONSIBILITIES
 *
 * 1. Validate the configured batch size.
 * 2. Retrieve currently healthy storage nodes.
 * 3. Check whether enough healthy nodes exist to satisfy replication.
 * 4. Extract healthy storage-node IDs.
 * 5. Find potentially over-replicated chunks in PostgreSQL.
 * 6. Delegate each candidate to ExcessReplicaCleanupService.
 * 7. Keep track of successfully cleaned candidates.
 *
 * IMPORTANT DISTINCTION
 *
 * This worker does not decide which individual replica
 * can safely be deleted.
 *
 * ExcessReplicaCleanupService performs that decision.
 *
 * It checks preferred placement, available replicas,
 * replication requirements and cleanup leases before
 * deleting any physical chunk.
 *
 * FAILURE ISOLATION
 *
 * Every candidate is processed independently.
 *
 * If cleanup fails for one chunk, the worker continues
 * processing the remaining candidates.
 *
 * SCHEDULING
 *
 * Spring automatically invokes cleanupExcessReplicas()
 * at the configured interval.
 *
 * Both the execution interval and maximum batch size
 * can be configured through application properties.
 */
@Component
@RequiredArgsConstructor
public class ExcessReplicaCleanupWorker {

    private static final Logger log =
            LoggerFactory.getLogger(ExcessReplicaCleanupWorker.class);


    /*
     * Finds chunks that currently have more healthy AVAILABLE
     * replicas than the configured replication factor.
     */
    private final ObjectChunkReplicaRepository replicaRepository;


    /*
     * Provides the list of storage nodes that are currently healthy.
     */
    private final StorageNodeHealthMonitor healthMonitor;


    /*
     * Provides the configured replication factor and storage-node settings.
     */
    private final StorageNodeProperties nodeProperties;


    /*
     * Performs the actual safety checks and physical replica deletion.
     */
    private final ExcessReplicaCleanupService cleanupService;


    /*
     * Maximum number of potentially over-replicated chunks
     * processed during one scheduled execution.
     *
     * Default value: 50.
     *
     * Limiting the batch prevents one execution from attempting
     * to process an unlimited number of chunks.
     */
    @Value("${storeapp.excess-replica-cleanup.batch-size:50}")
    private int batchSize;


    /**
     * Periodically discovers chunks that may have excess replicas.
     *
     * The method follows this sequence:
     *
     * 1. Validate the configured batch size.
     * 2. Retrieve the configured replication factor.
     * 3. Find currently healthy storage nodes.
     * 4. Skip execution if too few healthy nodes exist.
     * 5. Convert healthy nodes into a set of node IDs.
     * 6. Retrieve a bounded batch of potentially over-replicated chunks.
     * 7. Ask ExcessReplicaCleanupService to process each candidate.
     * 8. Log the number of successfully cleaned candidates.
     *
     * Every candidate is processed independently.
     * A failure affecting one candidate does not stop the remaining batch.
     *
     * IMPORTANT:
     *
     * The repository query only identifies potential candidates.
     *
     * The cleanup service performs the final safety checks
     * before deleting any physical replica.
     *
     * SCHEDULING:
     *
     * Default fixed delay: 60,000 milliseconds (60 seconds).
     *
     * The delay is measured after the previous execution finishes.
     *
     * BATCH SIZE:
     *
     * Default maximum: 50 candidates per execution.
     */
    @Scheduled(
            fixedDelayString =
                    "${storeapp.excess-replica-cleanup.interval-ms:60000}"
    )
    public void cleanupExcessReplicas() {

        // ============================================================
        // STEP 1: VALIDATE CONFIGURATION
        // ============================================================

        /*
         * The batch size must be positive.
         *
         * A zero or negative value would make the cleanup query
         * invalid or prevent useful work from being performed.
         */
        if (batchSize <= 0) {

            log.warn(
                    "Excess replica cleanup skipped: batch size must be positive."
            );

            return;
        }


        // ============================================================
        // STEP 2: READ THE REPLICATION REQUIREMENT
        // ============================================================

        /*
         * Retrieve the number of physical copies that StoreApp
         * attempts to maintain for each logical chunk.
         *
         * Example:
         *
         * replicationFactor = 2
         *
         * Each chunk should have two healthy available replicas.
         */
        int replicationFactor = nodeProperties.replicationFactor();


        // ============================================================
        // STEP 3: CHECK STORAGE NODE HEALTH
        // ============================================================

        /*
         * Retrieve storage nodes currently reported as healthy.
         *
         * The health monitor maintains the availability information
         * used by the coordinator.
         */
        List<StorageNodeProperties.Node> healthyNodes =
                healthMonitor.getAvailableNodes();


        /*
         * Do not reconcile excess replicas when fewer healthy nodes
         * are available than the configured replication factor.
         *
         * Example:
         *
         * Required replicas = 2
         * Healthy nodes     = 1
         *
         * Skipping cleanup prevents unnecessary changes
         * while the cluster cannot satisfy its replication requirement.
         */
        if (healthyNodes.size() < replicationFactor) {

            log.debug(
                    "Excess replica cleanup skipped: only {} healthy nodes available; "
                            + "{} required.",
                    healthyNodes.size(),
                    replicationFactor
            );

            return;
        }


        // ============================================================
        // STEP 4: EXTRACT HEALTHY STORAGE NODE IDS
        // ============================================================

        /*
         * The repository query needs storage-node IDs rather than
         * complete StorageNode objects.
         *
         * Collecting the IDs into a Set also ensures that duplicate
         * node IDs cannot appear in the query arguments.
         */
        Set<String> healthyNodeIds = healthyNodes.stream()
                .map(StorageNodeProperties.Node::id)
                .collect(Collectors.toSet());


        // ============================================================
        // STEP 5: FIND POTENTIALLY OVER-REPLICATED CHUNKS
        // ============================================================

        /*
         * Ask PostgreSQL to find logical chunks that have more
         * AVAILABLE replicas on healthy nodes than required.
         *
         * Query arguments:
         *
         * healthyNodeIds:
         * Only considers replicas on currently healthy nodes.
         *
         * replicationFactor:
         * Defines the required number of healthy replicas.
         *
         * batchSize:
         * Limits the number of candidates returned.
         *
         * The repository returns lightweight projections rather
         * than loading complete entity objects.
         */
        List<OverReplicatedChunkProjection> candidates =
                replicaRepository.findOverReplicatedChunksOnHealthyNodes(
                        healthyNodeIds,
                        replicationFactor,
                        batchSize
                );


        /*
         * There is no excess-replica cleanup work during this cycle.
         *
         * Return early instead of processing an empty list.
         */
        if (candidates.isEmpty()) {

            log.debug("No over-replicated chunks found.");

            return;
        }


        log.info(
                "Found {} potentially over-replicated chunks.",
                candidates.size()
        );


        // ============================================================
        // STEP 6: PROCESS EACH CANDIDATE INDEPENDENTLY
        // ============================================================

        // Track how many cleanup operations successfully completed.
        int cleanedCount = 0;


        /*
         * Each candidate is processed independently.
         *
         * This ensures that one failed cleanup does not prevent
         * the worker from processing the remaining candidates.
         */
        for (OverReplicatedChunkProjection candidate : candidates) {

            try {

                // Record this examination before evaluating cleanup eligibility.
// Temporarily blocked candidates must not monopolize every batch.
                int updatedRows = replicaRepository.markExcessReplicaCleanupChecked(
                        candidate.getObjectId(),
                        candidate.getChunkNumber()
                );

// The logical chunk might have been deleted after the query ran.
                if (updatedRows == 0) {
                    log.debug(
                            "Skipping excess-replica cleanup for object {} chunk {}. "
                                    + "The logical chunk no longer exists.",
                            candidate.getObjectId(),
                            candidate.getChunkNumber()
                    );

                    continue;
                }

                boolean cleaned =
                        cleanupService.cleanupExcessReplica(candidate);


                /*
                 * Count only operations that report successful cleanup.
                 *
                 * A skipped operation does not increment this counter.
                 */
                if (cleaned) {

                    cleanedCount++;
                }

            } catch (IOException | RuntimeException exception) {

                /*
                 * FAILURE ISOLATION
                 *
                 * If one candidate fails, log the problem
                 * and continue processing the remaining candidates.
                 *
                 * The next scheduled execution can retry eligible work.
                 */
                log.error(
                        "Failed to clean excess replica for object {}, chunk {}.",
                        candidate.getObjectId(),
                        candidate.getChunkNumber(),
                        exception
                );
            }
        }


        // ============================================================
        // STEP 7: REPORT EXECUTION RESULTS
        // ============================================================

        /*
         * Log a summary of this scheduled execution.
         *
         * Candidates:
         * Total number of potentially over-replicated chunks retrieved.
         *
         * Successfully cleaned:
         * Number of candidates for which the cleanup service
         * reported successful completion.
         */
        log.info(
                "Excess replica cleanup execution completed. "
                        + "Candidates={}, successfully cleaned={}.",
                candidates.size(),
                cleanedCount
        );
    }
}