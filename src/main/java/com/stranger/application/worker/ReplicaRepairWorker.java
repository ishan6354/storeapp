package com.stranger.application.worker;

import com.stranger.application.config.StorageNodeProperties;

import com.stranger.application.domain.ChunkAvailabilityStatus;

import com.stranger.application.repository.ObjectChunkRepository;
import com.stranger.application.repository.UnderReplicatedChunkProjection;

import com.stranger.application.service.ChunkAvailabilityService;
import com.stranger.application.service.DistributedChunkMetadataService;
import com.stranger.application.service.ReplicaRepairService;
import com.stranger.application.service.StorageNodeHealthMonitor;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;


/**
 * Background worker responsible for finding and repairing
 * under-replicated chunks.
 *
 * A distributed chunk should have a configured number of
 * physical copies across different storage nodes.
 *
 * For example:
 *
 *     Replication factor = 2
 *
 *     Chunk 1:
 *       storage-node-1 -> AVAILABLE
 *       storage-node-2 -> MISSING
 *       storage-node-3 -> AVAILABLE
 *
 *     The chunk currently has two available replicas.
 *
 * This worker periodically checks the cluster and identifies
 * chunks that need additional replicas.
 *
 * MAIN RESPONSIBILITIES
 *
 * 1. Recover repair claims abandoned by previously running workers.
 * 2. Check how many storage nodes are currently healthy.
 * 3. Find chunks that have fewer replicas than required.
 * 4. Assess whether each chunk has a usable source replica.
 * 5. Delegate actual repair operations to ReplicaRepairService.
 * 6. Log failures without stopping the entire repair batch.
 *
 * IMPORTANT DISTINCTION
 *
 * This worker does not copy chunk data itself.
 *
 * ReplicaRepairService performs the actual repair:
 * downloading an existing replica, verifying it and storing
 * a replacement on another storage node.
 *
 * SCHEDULING
 *
 * The worker is executed automatically using Spring's @Scheduled.
 * Its interval and batch size are configurable through application
 * properties.
 */
@Component
@ConditionalOnProperty(
        prefix = "storeapp.repair",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true
)
@RequiredArgsConstructor
public class ReplicaRepairWorker {

    private static final Logger log =
            LoggerFactory.getLogger(ReplicaRepairWorker.class);


    // Finds logical chunks that currently need additional replicas.
    private final ObjectChunkRepository chunkRepository;

    // Performs the actual copying and verification of replica data.
    private final ReplicaRepairService repairService;

    // Provides the current health status of configured storage nodes.
    private final StorageNodeHealthMonitor healthMonitor;

    // Contains the configured replication factor and storage-node settings.
    private final StorageNodeProperties nodeProperties;

    // Recovers repair operations abandoned by crashed workers.
    private final DistributedChunkMetadataService metadataService;

    // Determines whether a chunk has a usable source replica.
    private final ChunkAvailabilityService availabilityService;


    /*
     * Maximum number of under-replicated chunks processed
     * during a single scheduled execution.
     *
     * A bounded batch prevents one execution from trying to
     * process every under-replicated chunk in a large cluster.
     */
    @Value("${storeapp.repair.batch-size:50}")
    private int batchSize;


    /**
     * Periodically discovers and repairs under-replicated chunks.
     *
     * The fixed delay is measured after the previous execution finishes.
     *
     * Default interval: 60 seconds.
     *
     * The processing sequence is:
     *
     * 1. Recover expired repair leases.
     * 2. Check the number of healthy storage nodes.
     * 3. Retrieve a bounded batch of under-replicated chunks.
     * 4. Assess the availability of every candidate chunk.
     * 5. Delegate eligible repairs to ReplicaRepairService.
     *
     * Each chunk is processed independently.
     * A failure involving one chunk must not prevent the remaining
     * chunks in the batch from being considered.
     */
    @Scheduled(
            fixedDelayString = "${storeapp.repair.interval-ms:60000}"
    )
    public void repairUnderReplicatedChunks() {

        // ============================================================
        // STEP 1: RECOVER EXPIRED REPAIR CLAIMS
        // ============================================================

        /*
         * A coordinator could crash after acquiring a repair lease.
         *
         * When that happens, the lease eventually expires.
         * Recovering expired claims allows another repair attempt
         * to proceed instead of leaving the chunk permanently claimed.
         */
        int recoveredClaims =
                metadataService.recoverExpiredRepairClaims(batchSize);

        if (recoveredClaims > 0) {

            log.warn(
                    "Recovered {} expired replica repair claims.",
                    recoveredClaims
            );
        }


        // ============================================================
        // STEP 2: CHECK STORAGE NODE AVAILABILITY
        // ============================================================

        // Read the replication factor configured for StoreApp.
        int requiredReplicas = nodeProperties.replicationFactor();

        /*
         * Retrieve storage nodes that are currently considered healthy.
         *
         * An unhealthy node should not be selected as a repair destination.
         */
        List<StorageNodeProperties.Node> healthyNodes =
                healthMonitor.getAvailableNodes();


        /*
         * Check whether the cluster has enough healthy nodes
         * to satisfy the configured replication factor.
         *
         * Example:
         *
         * Required replicas = 2
         * Healthy nodes     = 1
         *
         * Repair cannot restore the required replication factor.
         *
         * Skip this repair cycle instead of performing operations
         * that cannot achieve the desired result.
         */
        if (healthyNodes.size() < requiredReplicas) {

            log.warn(
                    "Replica repair skipped. Required healthy nodes: {}, available: {}",
                    requiredReplicas,
                    healthyNodes.size()
            );

            return;
        }


        // ============================================================
        // STEP 3: FIND UNDER-REPLICATED CHUNKS
        // ============================================================

        /*
         * The database query expects storage-node IDs rather than
         * complete StorageNode objects.
         *
         * Extract the IDs from the healthy-node list.
         */
        List<String> healthyNodeIds = healthyNodes.stream()
                .map(StorageNodeProperties.Node::id)
                .toList();


        /*
         * Retrieve a limited batch of chunks that currently have
         * fewer AVAILABLE replicas than the required replication factor.
         *
         * The query considers the supplied healthy storage nodes.
         *
         * Returning a projection avoids loading complete entity
         * objects when only a few fields are needed.
         */
        List<UnderReplicatedChunkProjection> chunks =
                chunkRepository.findUnderReplicatedChunksOnHealthyNodes(
                        requiredReplicas,
                        batchSize,
                        healthyNodeIds
                );


        // Nothing needs repairing during this execution.
        if (chunks.isEmpty()) {

            log.debug("No under-replicated chunks found.");

            return;
        }


        log.info(
                "Found {} under-replicated chunks. Starting repair.",
                chunks.size()
        );


        // ============================================================
        // STEP 4: PROCESS EACH CHUNK INDEPENDENTLY
        // ============================================================

        for (UnderReplicatedChunkProjection chunk : chunks) {

            try {


                // Record this examination before evaluating availability.
                // Even temporarily unavailable chunks must not monopolize
                // the first repair batch on every scheduled execution.
                int updatedRows = chunkRepository.markRepairChecked(
                        chunk.getObjectId(),
                        chunk.getChunkNumber()
                );

                // The logical chunk may have been deleted after the query ran.
                if (updatedRows == 0) {
                    log.debug(
                            "Skipping repair for object {} chunk {}. "
                                    + "The logical chunk no longer exists.",
                            chunk.getObjectId(),
                            chunk.getChunkNumber()
                    );

                    continue;
                }

                /*
                 * Check whether the chunk currently has a usable
                 * source replica.
                 *
                 * The database query may have executed a short time ago.
                 * Its result might already be outdated.
                 *
                 * Another worker could have repaired this chunk
                 * between the query and the current iteration.
                 */
                // Get the current availability classification of this chunk.
                ChunkAvailabilityStatus status = availabilityService.assess(
                        chunk.getObjectId(),
                        chunk.getChunkNumber()
                );


                /*
                 * CASE 1: THE CHUNK IS ALREADY HEALTHY
                 *
                 * Another process may have completed the repair
                 * after the candidate query was executed.
                 *
                 * There is no reason to repair it again.
                 */
                if (status == ChunkAvailabilityStatus.HEALTHY) {

                    log.debug(
                            "Skipping repair for object {} chunk {}. It is already healthy.",
                            chunk.getObjectId(),
                            chunk.getChunkNumber()
                    );

                    continue;
                }


                /*
                 * CASE 2: ALL RECORDED COPIES ARE LOST
                 *
                 * CONFIRMED_LOSS means there is no usable replica
                 * from which the original chunk can be reconstructed.
                 *
                 * Creating another replica is impossible without
                 * a valid source copy.
                 */
                if (status == ChunkAvailabilityStatus.CONFIRMED_LOSS) {

                    log.error(
                            "CONFIRMED DATA LOSS: object {} chunk {} has no usable replicas. Repair skipped.",
                            chunk.getObjectId(),
                            chunk.getChunkNumber()
                    );

                    continue;
                }


                /*
                 * CASE 3: A USABLE SOURCE CANNOT CURRENTLY BE CONFIRMED
                 *
                 * TEMPORARILY_UNAVAILABLE:
                 * A source might exist, but its current availability
                 * cannot be established.
                 *
                 * NO_VERIFIED_COPY:
                 * No verified source is currently available.
                 *
                 * We avoid attempting a repair without a trustworthy
                 * source of chunk data.
                 */
                if (status == ChunkAvailabilityStatus.TEMPORARILY_UNAVAILABLE
                        || status == ChunkAvailabilityStatus.NO_VERIFIED_COPY) {

                    log.warn(
                            "Cannot repair object {} chunk {}. Availability status: {}",
                            chunk.getObjectId(),
                            chunk.getChunkNumber(),
                            status
                    );

                    continue;
                }


                // ====================================================
                // STEP 5: DELEGATE THE ACTUAL REPAIR
                // ====================================================

                /*
                 * The chunk has passed the availability checks.
                 *
                 * ReplicaRepairService now handles:
                 *
                 * - Selecting a suitable source replica.
                 * - Selecting a destination node.
                 * - Acquiring a repair lease.
                 * - Downloading the source data.
                 * - Verifying its checksum.
                 * - Uploading it to the destination.
                 * - Verifying the destination copy.
                 * - Updating replica metadata.
                 */
                boolean repaired = repairService.repairChunk(chunk);


                if (repaired) {

                    log.info(
                            "Successfully repaired object {} chunk {}.",
                            chunk.getObjectId(),
                            chunk.getChunkNumber()
                    );

                } else {

                    /*
                     * The repair service may return false when
                     * another process already owns the repair lease
                     * or when no eligible destination is available.
                     *
                     * This is not necessarily an application failure.
                     */
                    log.debug(
                            "Repair skipped for object {} chunk {}. "
                                    + "Another repair may already be active.",
                            chunk.getObjectId(),
                            chunk.getChunkNumber()
                    );
                }


            } catch (IOException | RuntimeException exception) {

                /*
                 * ISOLATED FAILURE HANDLING
                 *
                 * Suppose this batch contains 10 chunks.
                 *
                 * If repairing chunk 3 fails, we still want to
                 * attempt repairs for chunks 4 through 10.
                 *
                 * Therefore, the exception is caught inside
                 * the loop rather than outside the entire batch.
                 */
                log.error(
                        "Repair failed for object {} chunk {}.",
                        chunk.getObjectId(),
                        chunk.getChunkNumber(),
                        exception
                );
            }
        }
    }
}