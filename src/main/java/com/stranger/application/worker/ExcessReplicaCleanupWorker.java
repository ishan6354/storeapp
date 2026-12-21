package com.stranger.application.worker;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.OverReplicatedChunkProjection;
import com.stranger.application.service.ExcessReplicaCleanupService;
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

@Component
@RequiredArgsConstructor
public class ExcessReplicaCleanupWorker {

    private final ObjectChunkReplicaRepository replicaRepository;

    private final StorageNodeHealthMonitor healthMonitor;

    private final StorageNodeProperties nodeProperties;

    private final ExcessReplicaCleanupService cleanupService;

    // Maximum number of over-replicated chunks processed per execution.
    @Value("${storeapp.excess-replica-cleanup.batch-size:50}")
    private int batchSize;

    private static final Logger log =
            LoggerFactory.getLogger(ExcessReplicaCleanupWorker.class);

    // Run periodically to discover and remove excess replicas.
    @Scheduled(
            fixedDelayString =
                    "${storeapp.excess-replica-cleanup.interval-ms:60000}"
    )
    public void cleanupExcessReplicas() {

        // Validate the configured batch size.
        if (batchSize <= 0) {
            log.warn("Excess replica cleanup skipped: batch size must be positive.");
            return;
        }

        int replicationFactor = nodeProperties.replicationFactor();

        // Get the currently healthy storage nodes.
        List<StorageNodeProperties.Node> healthyNodes =
                healthMonitor.getAvailableNodes();

        // Do not reconcile when there are insufficient healthy nodes.
        if (healthyNodes.size() < replicationFactor) {
            log.debug(
                    "Excess replica cleanup skipped: only {} healthy nodes available; "
                            + "{} required.",
                    healthyNodes.size(),
                    replicationFactor
            );
            return;
        }

        // Extract healthy node IDs for the database query.
        Set<String> healthyNodeIds = healthyNodes.stream()
                .map(StorageNodeProperties.Node::id)
                .collect(Collectors.toSet());

        // Find chunks having more healthy AVAILABLE replicas
        // than the configured replication factor.
        List<OverReplicatedChunkProjection> candidates =
                replicaRepository.findOverReplicatedChunksOnHealthyNodes(
                        healthyNodeIds,
                        replicationFactor,
                        batchSize
                );

        if (candidates.isEmpty()) {
            log.debug("No over-replicated chunks found.");
            return;
        }

        log.info(
                "Found {} potentially over-replicated chunks.",
                candidates.size()
        );

        int cleanedCount = 0;

        // Process each candidate independently so one failure
        // does not prevent cleanup of the remaining candidates.
        for (OverReplicatedChunkProjection candidate : candidates) {

            try {

                boolean cleaned = cleanupService.cleanupExcessReplica(candidate);

                if (cleaned) {
                    cleanedCount++;
                }

            } catch (IOException | RuntimeException exception) {

                log.error(
                        "Failed to clean excess replica for object {}, chunk {}.",
                        candidate.getObjectId(),
                        candidate.getChunkNumber(),
                        exception
                );
            }
        }

        log.info(
                "Excess replica cleanup execution completed. "
                        + "Candidates={}, successfully cleaned={}.",
                candidates.size(),
                cleanedCount
        );
    }
}