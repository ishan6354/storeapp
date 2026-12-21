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


/**
 * Removes corrupted physical chunk replicas from storage nodes.
 *
 * ReplicaVerificationService periodically checks whether physical
 * replicas still contain the correct data.
 *
 * When a replica fails its integrity checks, its database status
 * becomes CORRUPT.
 *
 * This service is responsible for removing that corrupted physical
 * copy and updating its corresponding database metadata.
 *
 * CLEANUP WORKFLOW
 *
 * 1. Identify the object, chunk and storage node.
 * 2. Find the storage node's configuration.
 * 3. Check whether the node is currently healthy.
 * 4. Calculate the cleanup lease expiration.
 * 5. Acquire exclusive cleanup ownership through PostgreSQL.
 * 6. Delete the physical chunk from the storage node.
 * 7. Mark the replica MISSING in PostgreSQL.
 * 8. Release the cleanup lease.
 *
 * CONCURRENCY SAFETY
 *
 * Multiple coordinator instances may discover the same corrupted
 * replica simultaneously.
 *
 * A cleanup lease ensures that only one coordinator owns
 * the physical cleanup operation at a time.
 *
 * The lease contains a unique UUID token.
 *
 * The token is checked when updating metadata and releasing
 * the lease, preventing one coordinator from modifying
 * another coordinator's cleanup operation.
 *
 * FAILURE HANDLING
 *
 * If the storage node is unhealthy, cleanup is skipped.
 *
 * If another coordinator owns the cleanup lease, this invocation
 * is skipped.
 *
 * If physical deletion fails, the database is not incorrectly
 * updated to indicate successful cleanup.
 *
 * The lease is released in a finally block so that it is released
 * whether the operation succeeds or fails.
 *
 * IMPORTANT DISTINCTION
 *
 * This service handles the physical deletion of corrupted replicas.
 *
 * ReplicaRepairService is responsible for creating replacement
 * replicas when the remaining replication factor is insufficient.
 */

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



    /**
     * Attempts to remove one corrupted physical replica.
     *
     * The method first verifies that the target storage node is healthy.
     *
     * It then acquires a cleanup lease before performing network I/O.
     * This prevents multiple coordinators from attempting to clean
     * the same replica simultaneously.
     *
     * After acquiring the lease:
     *
     * 1. The physical chunk is deleted from the storage node.
     * 2. PostgreSQL is updated to mark the replica MISSING.
     * 3. The cleanup lease is released.
     *
     * The lease is released in a finally block, regardless of whether
     * physical deletion and metadata updates succeed.
     *
     * RETURN VALUE
     *
     * true:
     * Physical cleanup succeeded and the metadata transition
     * was accepted.
     *
     * false:
     * The node was unhealthy, another coordinator already owned
     * the cleanup operation, or the metadata transition was rejected.
     *
     * EXCEPTIONS
     *
     * IOException:
     * Physical communication or deletion failed.
     *
     * IllegalArgumentException:
     * The supplied storage node ID is not configured.
     *
     * IllegalStateException:
     * The configured cleanup lease duration is invalid.
     *
     * @param replica database projection identifying the corrupted replica
     * @return true when cleanup and the metadata update both succeed
     * @throws IOException when communication with the storage node fails
     */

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