package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.repository.CorruptReplicaProjection;
import com.stranger.application.storage.StorageNodeClient;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class CorruptReplicaCleanupService {

    private final StorageNodeProperties nodeProperties;

    private final StorageNodeHealthMonitor healthMonitor;

    private final StorageNodeClient storageNodeClient;

    private final DistributedChunkMetadataService metadataService;

    // How long a coordinator can own a cleanup operation.
    @Value("${storeapp.replica-cleanup.lease-minutes:10}")
    private long cleanupLeaseMinutes;

    private static final Logger log =
            LoggerFactory.getLogger(CorruptReplicaCleanupService.class);


    public boolean cleanupCorruptReplica(
            CorruptReplicaProjection replica
    ) throws IOException {

        UUID objectId = replica.getObjectId();

        int chunkNumber = replica.getChunkNumber();

        String nodeId = replica.getNodeId();

        // Find the storage node configuration.
        StorageNodeProperties.Node node = nodeProperties.nodes()
                .stream()
                .filter(candidate -> candidate.id().equals(nodeId))
                .findFirst()
                .orElseThrow(() ->
                        new IllegalArgumentException(
                                "Unknown storage node: " + nodeId
                        )
                );

        // Never attempt physical cleanup on an unhealthy node.
        boolean nodeHealthy = healthMonitor.getAvailableNodes()
                .stream()
                .anyMatch(availableNode ->
                        availableNode.id().equals(nodeId)
                );

        if (!nodeHealthy) {
            return false;
        }

        if (cleanupLeaseMinutes <= 0) {
            throw new IllegalStateException(
                    "Cleanup lease duration must be positive."
            );
        }

        // Calculate the cleanup lease expiration.
        Instant leaseUntil = Instant.now()
                .plus(Duration.ofMinutes(cleanupLeaseMinutes));

        // Claim this corrupted replica before performing network I/O.
        Optional<UUID> leaseTokenResult =
                metadataService.claimCorruptReplicaCleanup(
                        objectId,
                        chunkNumber,
                        nodeId,
                        leaseUntil
                );

        // Another coordinator may already own the cleanup operation.
        if (leaseTokenResult.isEmpty()) {
            return false;
        }

        UUID leaseToken = leaseTokenResult.get();

        try {

            // Delete the corrupted physical chunk from the storage node.
            storageNodeClient.deleteChunk(
                    node,
                    objectId,
                    chunkNumber
            );

            // Update PostgreSQL only after physical deletion succeeds.
            boolean cleaned = metadataService.markCorruptReplicaCleaned(
                    objectId,
                    chunkNumber,
                    nodeId,
                    leaseToken
            );

            if (!cleaned) {

                log.warn(
                        "Physical cleanup succeeded, but metadata transition "
                                + "was rejected for object {}, chunk {}, node {}.",
                        objectId,
                        chunkNumber,
                        nodeId
                );

                return false;
            }

            log.info(
                    "Successfully cleaned corrupted replica: "
                            + "object={}, chunk={}, node={}",
                    objectId,
                    chunkNumber,
                    nodeId
            );

            return true;

        } finally {

            // Release the lease after success or failure.
            // Token validation prevents releasing another coordinator's lease.
            metadataService.releaseCorruptReplicaCleanup(
                    objectId,
                    chunkNumber,
                    nodeId,
                    leaseToken
            );
        }
    }
}