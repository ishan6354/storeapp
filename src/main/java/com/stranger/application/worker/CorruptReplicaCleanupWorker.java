package com.stranger.application.worker;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.repository.CorruptReplicaProjection;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.service.CorruptReplicaCleanupService;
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
public class CorruptReplicaCleanupWorker {

    private static final Logger log =
            LoggerFactory.getLogger(CorruptReplicaCleanupWorker.class);

    private final ObjectChunkReplicaRepository replicaRepository;

    private final CorruptReplicaCleanupService cleanupService;

    private final StorageNodeHealthMonitor healthMonitor;

    // Maximum corrupted replicas processed during one cleanup cycle.
    @Value("${storeapp.replica-cleanup.batch-size:50}")
    private int batchSize;


    @Scheduled(
            fixedDelayString = "${storeapp.replica-cleanup.interval-ms:60000}"
    )
    public void cleanupCorruptReplicas() {

        // Validate the configured batch size.
        if (batchSize < 1) {
            log.error("Corrupt replica cleanup skipped. Batch size must be positive.");
            return;
        }

        // Retrieve storage nodes currently reported healthy by Redis.
        List<StorageNodeProperties.Node> healthyNodes =
                healthMonitor.getAvailableNodes();

        // Physical cleanup cannot happen on unreachable nodes.
        if (healthyNodes.isEmpty()) {
            log.debug(
                    "Corrupt replica cleanup skipped. No healthy storage nodes."
            );
            return;
        }

        // Extract healthy node IDs for the PostgreSQL query.
        List<String> healthyNodeIds = healthyNodes.stream()
                .map(StorageNodeProperties.Node::id)
                .toList();

        // Retrieve a bounded batch of corrupted replicas eligible for cleanup.
        List<CorruptReplicaProjection> replicas =
                replicaRepository.findCorruptReplicasForCleanup(
                        healthyNodeIds,
                        batchSize
                );

        if (replicas.isEmpty()) {
            log.debug("No corrupted replicas require cleanup.");
            return;
        }

        log.info(
                "Found {} corrupted replicas eligible for cleanup.",
                replicas.size()
        );

        // Process each corrupted replica independently.
        for (CorruptReplicaProjection replica : replicas) {

            try {

                boolean cleaned =
                        cleanupService.cleanupCorruptReplica(replica);

                if (cleaned) {

                    log.info(
                            "Cleaned corrupted replica: object={}, chunk={}, node={}",
                            replica.getObjectId(),
                            replica.getChunkNumber(),
                            replica.getNodeId()
                    );

                } else {

                    log.debug(
                            "Cleanup skipped for object {}, chunk {}, node {}. "
                                    + "The replica may have been claimed by another coordinator.",
                            replica.getObjectId(),
                            replica.getChunkNumber(),
                            replica.getNodeId()
                    );
                }

            } catch (IOException | RuntimeException exception) {

                // One failed cleanup must not prevent other replicas
                // from being processed.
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
