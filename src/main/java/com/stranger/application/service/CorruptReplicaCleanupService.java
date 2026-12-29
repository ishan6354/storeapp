package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.repository.CorruptReplicaProjection;
import com.stranger.application.repository.ReplicaVerificationProjection;
import com.stranger.application.storage.StorageNodeClient;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.List;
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

    // Verifies alternate replicas before corrupt-file cleanup.
    private final ReplicaVerificationService replicaVerificationService;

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

        // Find the configured storage node.
        StorageNodeProperties.Node node = nodeProperties.nodes()
                .stream()
                .filter(candidate -> candidate.id().equals(nodeId))
                .findFirst()
                .orElseThrow(() ->
                        new IllegalArgumentException(
                                "Unknown storage node: " + nodeId
                        )
                );

        // Read the currently healthy storage nodes.
        var healthyNodes = healthMonitor.getAvailableNodes();

        boolean targetHealthy = healthyNodes.stream()
                .anyMatch(candidate -> candidate.id().equals(nodeId));

        if (!targetHealthy) {
            return false;
        }

        if (cleanupLeaseMinutes <= 0) {
            throw new IllegalStateException(
                    "Cleanup lease duration must be positive."
            );
        }

        // Supply only healthy node IDs to the candidate query.
        List<String> healthyNodeIds = healthyNodes.stream()
                .map(StorageNodeProperties.Node::id)
                .distinct()
                .toList();

        // Discover alternative AVAILABLE copies on other nodes.
        List<ReplicaVerificationProjection> candidates =
                metadataService.findAvailableReplicasForCorruptCleanup(
                        objectId,
                        chunkNumber,
                        nodeId,
                        healthyNodeIds
                );

        if (candidates.isEmpty()) {

            log.warn(
                    "Preserving corrupt replica: no healthy alternate "
                            + "replica is available for verification. "
                            + "object={}, chunk={}, node={}",
                    objectId,
                    chunkNumber,
                    nodeId
            );

            return false;
        }

        /*
         * Try each alternate replica independently.
         *
         * AVAILABLE metadata alone is not sufficient. The physical
         * bytes must pass size and SHA-256 verification.
         */
        for (ReplicaVerificationProjection candidate : candidates) {

            Optional<ReplicaVerificationService.VerifiedReplicaLease>
                    verificationResult;

            try {

                verificationResult =
                        replicaVerificationService.verifyReplicaForCorruptCleanup(
                                candidate
                        );

            } catch (IOException | RestClientException exception) {

                // A temporary failure on one node must not prevent
                // trying another healthy alternate replica.
                log.warn(
                        "Could not verify alternate replica. "
                                + "object={}, chunk={}, candidateNode={}. "
                                + "Trying another candidate.",
                        objectId,
                        chunkNumber,
                        candidate.getNodeId(),
                        exception
                );

                continue;
            }

            if (verificationResult.isEmpty()) {
                continue;
            }

            /*
             * The verified lease remains active throughout this block.
             *
             * Closing the handle stops its heartbeat and releases
             * its verification lease.
             */
            try (ReplicaVerificationService.VerifiedReplicaLease
                         verifiedLease = verificationResult.get()) {

                // Abort if the heartbeat has already detected lost ownership.
                try {
                    verifiedLease.assertOwned();
                } catch (IllegalStateException exception) {

                    log.warn(
                            "Verified alternate replica lost its lease. "
                                    + "Preserving corrupt replica. "
                                    + "object={}, chunk={}, candidateNode={}",
                            objectId,
                            chunkNumber,
                            candidate.getNodeId(),
                            exception
                    );

                    continue;
                }

                Instant cleanupLeaseUntil = Instant.now()
                        .plus(Duration.ofMinutes(cleanupLeaseMinutes));

                /*
                 * PostgreSQL validates both replicas under database locks:
                 *
                 * - The alternate must still own its verified lease.
                 * - The target must still be CORRUPT and claimable.
                 */
                Optional<UUID> cleanupLeaseResult =
                        metadataService.claimCorruptReplicaCleanup(
                                objectId,
                                chunkNumber,
                                nodeId,
                                verifiedLease.nodeId(),
                                verifiedLease.leaseToken(),
                                cleanupLeaseUntil
                        );

                if (cleanupLeaseResult.isEmpty()) {
                    continue;
                }

                UUID cleanupLeaseToken = cleanupLeaseResult.get();

                try {

                    // Recheck the alternate lease immediately before deletion.
                    verifiedLease.assertOwned();

                    // Delete only after an alternate physical copy was verified.
                    storageNodeClient.deleteChunk(
                            node,
                            objectId,
                            chunkNumber
                    );

                    // Update PostgreSQL after physical deletion succeeds.
                    boolean cleaned = metadataService.markCorruptReplicaCleaned(
                            objectId,
                            chunkNumber,
                            nodeId,
                            cleanupLeaseToken
                    );

                    if (!cleaned) {

                        log.warn(
                                "Physical cleanup succeeded, but metadata "
                                        + "transition was rejected. "
                                        + "object={}, chunk={}, node={}",
                                objectId,
                                chunkNumber,
                                nodeId
                        );

                        return false;
                    }

                    log.info(
                            "Successfully cleaned corrupted replica using "
                                    + "verified alternate node {}: "
                                    + "object={}, chunk={}, removedNode={}",
                            verifiedLease.nodeId(),
                            objectId,
                            chunkNumber,
                            nodeId
                    );

                    return true;

                } finally {

                    // Always release the target cleanup lease.
                    metadataService.releaseCorruptReplicaCleanup(
                            objectId,
                            chunkNumber,
                            nodeId,
                            cleanupLeaseToken
                    );
                }
            }
        }

        // Every candidate failed verification or could not be claimed.
        // Keep the corrupt physical bytes for possible manual recovery.
        log.warn(
                "Preserving corrupt replica: no independently verified "
                        + "alternate copy could be secured. "
                        + "object={}, chunk={}, node={}",
                objectId,
                chunkNumber,
                nodeId
        );

        return false;
    }
}