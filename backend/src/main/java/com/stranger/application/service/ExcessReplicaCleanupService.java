package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.ChunkReplicaStatus;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.OverReplicatedChunkProjection;
import com.stranger.application.storage.StorageNodeClient;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;



/**
 * Removes unnecessary physical replicas while preserving
 * the configured replication factor.
 *
 * Each logical chunk can have multiple physical copies stored
 * across different storage nodes.
 *
 * StoreApp may temporarily create additional replicas when
 * recovering from storage-node failures.
 *
 * Once the original preferred nodes become healthy again,
 * some temporary replacement replicas may no longer be necessary.
 *
 * This service identifies and safely removes those excess copies.
 *
 * MAIN RESPONSIBILITIES
 *
 * 1. Identify healthy storage nodes.
 * 2. Calculate the preferred placement of the chunk.
 * 3. Verify that every preferred node is healthy.
 * 4. Verify that every preferred node has an AVAILABLE replica.
 * 5. Confirm that the healthy replica count exceeds the
 *    configured replication factor.
 * 6. Select one healthy replica outside the preferred placement.
 * 7. Acquire exclusive cleanup ownership through a database lease.
 * 8. Delete the physical chunk from its storage node.
 * 9. Update the corresponding replica metadata.
 * 10. Release the cleanup lease.
 *
 * SAFETY RULES
 *
 * A replica must never be removed if doing so would reduce
 * the number of healthy available replicas below the
 * configured replication factor.
 *
 * A preferred replica must never be removed by this service.
 *
 * Cleanup is skipped while any preferred storage node is unhealthy.
 *
 * CONCURRENCY SAFETY
 *
 * Multiple coordinator instances may discover the same
 * excess replica simultaneously.
 *
 * A database cleanup lease identifies the coordinator
 * that currently owns the operation.
 *
 * Database locks protect the parent object, logical chunk
 * and candidate replica while cleanup ownership is claimed.
 *
 * IMPORTANT DISTINCTION
 *
 * This service handles excess replicas.
 *
 * CorruptReplicaCleanupService removes corrupted replicas.
 * DistributedObjectDeletionService removes all replicas
 * belonging to an object that is being deleted.
 */
@Service
@RequiredArgsConstructor
public class ExcessReplicaCleanupService {

    private final StorageNodeProperties nodeProperties;

    private final StorageNodeHealthMonitor healthMonitor;

    private final StorageNodeClient storageNodeClient;

    private final DistributedChunkMetadataService metadataService;

    private final ObjectChunkReplicaRepository replicaRepository;

    private final ChunkPlacementService placementService;

    // How long a coordinator can own a cleanup operation.
    @Value("${storeapp.replica-cleanup.lease-minutes:10}")
    private long cleanupLeaseMinutes;

    private static final Logger log =
            LoggerFactory.getLogger(ExcessReplicaCleanupService.class);



    /**
     * Attempts to remove one unnecessary replica of a logical chunk.
     *
     * The method first determines which storage nodes should
     * ideally contain the chunk.
     *
     * It only proceeds when:
     *
     * - Enough storage nodes are healthy.
     * - Every preferred storage node is healthy.
     * - Every preferred node has an AVAILABLE replica.
     * - The healthy AVAILABLE replica count exceeds the replication factor.
     *
     * It then selects one healthy AVAILABLE replica outside
     * the preferred placement.
     *
     * Before physical deletion, the method acquires a database
     * cleanup lease.
     *
     * After the lease is acquired:
     *
     * 1. The physical chunk is deleted from the selected node.
     * 2. PostgreSQL is updated to mark the replica MISSING.
     * 3. The cleanup lease is released.
     *
     * The lease is released in a finally block, even if physical
     * deletion or metadata updating fails.
     *
     * @param chunk projection identifying an over-replicated logical chunk
     * @return true when cleanup completes; false when safety conditions
     *         prevent cleanup or another coordinator owns the operation
     * @throws IOException if communication with the storage node fails
     * @throws IllegalStateException if the configured cleanup lease duration
     *         is invalid
     */

    public boolean cleanupExcessReplica(
            OverReplicatedChunkProjection chunk
    ) throws IOException {

        UUID objectId = chunk.getObjectId();

        int chunkNumber = chunk.getChunkNumber();

        int replicationFactor = nodeProperties.replicationFactor();

        // Get the currently healthy storage nodes.
        List<StorageNodeProperties.Node> healthyNodes =
                healthMonitor.getAvailableNodes();

        // Convert healthy node configurations into a set of node IDs.
        Set<String> healthyNodeIds = healthyNodes.stream()
                .map(StorageNodeProperties.Node::id)
                .collect(Collectors.toSet());

        // There is nothing to reconcile if fewer than the required
        // number of storage nodes are healthy.
        if (healthyNodeIds.size() < replicationFactor) {
            return false;
        }

        // Calculate which nodes should ideally store this chunk.
        // This uses all configured nodes, not only currently healthy nodes.
        List<StorageNodeProperties.Node> preferredNodes =
                placementService.selectPreferredNodesForChunk(
                        objectId,
                        chunkNumber
                );

        Set<String> preferredNodeIds = preferredNodes.stream()
                .map(StorageNodeProperties.Node::id)
                .collect(Collectors.toSet());

        // Never remove replicas while a preferred node is unhealthy.
        if (!healthyNodeIds.containsAll(preferredNodeIds)) {
            return false;
        }

        // Load the current replica records for this logical chunk.
        var replicas = replicaRepository
                .findAllById_ObjectIdAndId_ChunkNumber(
                        objectId,
                        chunkNumber
                );

        // Find replicas that are AVAILABLE and stored on healthy nodes.
        Set<String> availableHealthyNodeIds = replicas.stream()
                .filter(replica ->
                        replica.getStatus() == ChunkReplicaStatus.AVAILABLE
                )
                .map(replica -> replica.getId().getNodeId())
                .filter(healthyNodeIds::contains)
                .collect(Collectors.toSet());

        // Every preferred node must have a healthy AVAILABLE replica.
        if (!availableHealthyNodeIds.containsAll(preferredNodeIds)) {
            return false;
        }

        // Cleanup is unnecessary unless the healthy replica count
        // exceeds the configured replication factor.
        if (availableHealthyNodeIds.size() <= replicationFactor) {
            return false;
        }

        // Select one healthy, AVAILABLE replica that is not on
        // a preferred placement node.
        Optional<String> candidateNodeIdResult = replicas.stream()
                .filter(replica ->
                        replica.getStatus() == ChunkReplicaStatus.AVAILABLE
                )
                .map(replica -> replica.getId().getNodeId())
                .filter(healthyNodeIds::contains)
                .filter(nodeId -> !preferredNodeIds.contains(nodeId))
                .distinct()
                .sorted()
                .findFirst();

        if (candidateNodeIdResult.isEmpty()) {
            return false;
        }

        String nodeId = candidateNodeIdResult.get();

        // Resolve the storage node configuration.
        StorageNodeProperties.Node node = healthyNodes.stream()
                .filter(candidate -> candidate.id().equals(nodeId))
                .findFirst()
                .orElse(null);

        if (node == null) {
            return false;
        }

        // Validate the cleanup lease duration.
        if (cleanupLeaseMinutes <= 0) {
            throw new IllegalStateException(
                    "Cleanup lease duration must be positive."
            );
        }

        // Calculate when this cleanup lease expires.
        Instant leaseUntil = Instant.now()
                .plus(Duration.ofMinutes(cleanupLeaseMinutes));

        // Revalidate replica state and claim the cleanup lease
        // inside the metadata service's transaction.
        Optional<UUID> leaseTokenResult =
                metadataService.claimExcessReplicaCleanup(
                        objectId,
                        chunkNumber,
                        nodeId,
                        healthyNodeIds,
                        preferredNodeIds,
                        replicationFactor,
                        leaseUntil
                );

        // Another coordinator may already own cleanup,
        // or the replica state may have changed.
        if (leaseTokenResult.isEmpty()) {
            return false;
        }

        UUID leaseToken = leaseTokenResult.get();

        try {

            // Delete the excess physical chunk from its storage node.
            storageNodeClient.deleteChunk(
                    node,
                    objectId,
                    chunkNumber
            );

            // Update PostgreSQL only after physical deletion succeeds.
            metadataService.markExcessReplicaCleaned(
                    objectId,
                    chunkNumber,
                    nodeId,
                    leaseToken
            );

            log.info(
                    "Successfully cleaned excess replica: "
                            + "object={}, chunk={}, node={}",
                    objectId,
                    chunkNumber,
                    nodeId
            );

            return true;

        } finally {

            // Release the lease after success or failure.
            // Token validation prevents releasing another coordinator's lease.
            metadataService.releaseExcessReplicaCleanup(
                    objectId,
                    chunkNumber,
                    nodeId,
                    leaseToken
            );
        }
    }
}