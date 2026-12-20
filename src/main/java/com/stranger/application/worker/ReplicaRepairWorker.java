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
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;

@Component
@RequiredArgsConstructor
public class ReplicaRepairWorker {

    private static final Logger log =
            LoggerFactory.getLogger(ReplicaRepairWorker.class);

    private final ObjectChunkRepository chunkRepository;

    private final ReplicaRepairService repairService;

    private final StorageNodeHealthMonitor healthMonitor;

    private final StorageNodeProperties nodeProperties;

    private final DistributedChunkMetadataService metadataService;

    private final ChunkAvailabilityService availabilityService;

    // Maximum number of chunks processed during one repair cycle.
    @Value("${storeapp.repair.batch-size:50}")
    private int batchSize;


    @Scheduled(
            fixedDelayString = "${storeapp.repair.interval-ms:60000}"
    )
    public void repairUnderReplicatedChunks() {

        // First recover repair claims abandoned by crashed coordinators.
        int recoveredClaims =
                metadataService.recoverExpiredRepairClaims(batchSize);

        if (recoveredClaims > 0) {

            log.warn(
                    "Recovered {} expired replica repair claims.",
                    recoveredClaims
            );
        }

        int requiredReplicas = nodeProperties.replicationFactor();

        // Retrieve nodes whose latest health information is available in Redis.
        List<StorageNodeProperties.Node> healthyNodes =
                healthMonitor.getAvailableNodes();

        // We cannot restore the desired replication factor
        // without enough healthy storage nodes.
        if (healthyNodes.size() < requiredReplicas) {

            log.warn(
                    "Replica repair skipped. Required healthy nodes: {}, available: {}",
                    requiredReplicas,
                    healthyNodes.size()
            );

            return;
        }

        // Extract the IDs required by the PostgreSQL query.
        List<String> healthyNodeIds = healthyNodes.stream()
                .map(StorageNodeProperties.Node::id)
                .toList();

        // Retrieve a bounded batch of chunks that need additional replicas.
        List<UnderReplicatedChunkProjection> chunks =
                chunkRepository.findUnderReplicatedChunksOnHealthyNodes(
                        requiredReplicas,
                        batchSize,
                        healthyNodeIds
                );

        if (chunks.isEmpty()) {
            log.debug("No under-replicated chunks found.");
            return;
        }

        log.info(
                "Found {} under-replicated chunks. Starting repair.",
                chunks.size()
        );

        // Repair each chunk independently.
        for (UnderReplicatedChunkProjection chunk : chunks) {

            try {

                // Check whether the chunk has a usable source replica before attempting repair.
                var assessment = availabilityService.assess(
                        chunk.getObjectId(),
                        chunk.getChunkNumber()
                );

                // Another process may have repaired the chunk after the query ran.
                if (assessment.status() == ChunkAvailabilityStatus.HEALTHY) {

                    log.debug(
                            "Skipping repair for object {} chunk {}. It is already healthy.",
                            chunk.getObjectId(),
                            chunk.getChunkNumber()
                    );

                    continue;
                }

                // Every recorded replica is confirmed missing or corrupt.
                // There is no usable source from which to reconstruct this chunk.
                if (assessment.status() == ChunkAvailabilityStatus.CONFIRMED_LOSS) {

                    log.error(
                            "CONFIRMED DATA LOSS: object {} chunk {} has no usable replicas. Repair skipped.",
                            chunk.getObjectId(),
                            chunk.getChunkNumber()
                    );

                    continue;
                }

                // Do not attempt repair when no healthy source replica is currently reachable.
                if (assessment.status() == ChunkAvailabilityStatus.TEMPORARILY_UNAVAILABLE
                        || assessment.status() == ChunkAvailabilityStatus.NO_VERIFIED_COPY) {

                    log.warn(
                            "Cannot repair object {} chunk {}. Availability status: {}",
                            chunk.getObjectId(),
                            chunk.getChunkNumber(),
                            assessment.status()
                    );

                    continue;
                }

                // Attempt to restore the required replication factor.
                boolean repaired = repairService.repairChunk(chunk);

                if (repaired) {

                    log.info(
                            "Successfully repaired object {} chunk {}.",
                            chunk.getObjectId(),
                            chunk.getChunkNumber()
                    );

                } else {

                    log.debug(
                            "Repair skipped for object {} chunk {}. "
                                    + "Another repair may already be active.",
                            chunk.getObjectId(),
                            chunk.getChunkNumber()
                    );
                }

            } catch (IOException | RuntimeException exception) {

                // A failure affecting one chunk must not prevent
                // the remaining chunks from being processed.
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