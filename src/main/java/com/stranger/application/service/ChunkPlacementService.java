package com.stranger.application.service;

// Provides the list of configured storage nodes and replication settings.
import com.stranger.application.config.StorageNodeProperties;

// Thrown when there are not enough healthy nodes to satisfy replication.
import com.stranger.application.exception.InsufficientHealthyNodesException;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;


/**
 * Selects storage nodes for storing and repairing distributed chunks.
 *
 * StoreApp must decide where each chunk should be stored.
 * This class makes that decision using Rendezvous Hashing.
 *
 * Rendezvous Hashing assigns a deterministic score to every
 * combination of:
 *
 *     Object ID + Chunk Number + Storage Node ID
 *
 * Nodes with higher scores are preferred.
 *
 * The same inputs always produce the same node ranking.
 *
 * This class supports three operations:
 *
 * 1. Initial placement:
 *    Select healthy nodes for a new chunk.
 *
 * 2. Repair placement:
 *    Select a healthy node that does not already appear
 *    in the supplied set of existing replica node IDs.
 *
 * 3. Preferred placement:
 *    Calculate the ideal nodes for a chunk using every
 *    configured node, regardless of current health.
 *
 * The third operation is useful for excess-replica cleanup.
 */
@Service
@RequiredArgsConstructor
public class ChunkPlacementService {

    /*
     * Contains the configured storage nodes and replication factor.
     */
    private final StorageNodeProperties nodeProperties;

    /*
     * Tracks which storage nodes are currently healthy.
     */
    private final StorageNodeHealthMonitor healthMonitor;


    /**
     * Selects the storage nodes that should initially receive a chunk.
     *
     * Only healthy nodes are considered.
     *
     * For example:
     *
     *     Replication factor = 2
     *
     *     Healthy nodes:
     *     - storage-node-1
     *     - storage-node-2
     *     - storage-node-3
     *
     *     Selected nodes:
     *     - The two nodes with the highest placement scores.
     *
     * @param objectId identifier of the object containing the chunk
     * @param chunkNumber position of the chunk within the object
     * @return the selected storage nodes
     * @throws IllegalArgumentException if the object ID or chunk number is invalid
     * @throws InsufficientHealthyNodesException if too few healthy nodes exist
     */
    public List<StorageNodeProperties.Node> selectNodesForChunk(
            UUID objectId,
            int chunkNumber
    ) {

        // Validate the identifiers before calculating placement scores.
        validateChunkIdentity(objectId, chunkNumber);


        /*
         * Ask the health monitor for currently healthy nodes.
         *
         * An unhealthy node must not receive a new replica because
         * the coordinator cannot currently confirm that it can
         * accept storage requests.
         */
        List<StorageNodeProperties.Node> healthyNodes =
                healthMonitor.getAvailableNodes();


        // Read the required number of replicas from application configuration.
        int requiredReplicas = nodeProperties.replicationFactor();


        /*
         * Check that enough healthy nodes exist.
         *
         * We need distinct nodes for replication.
         *
         * For example:
         *
         * Required replicas = 2
         * Healthy nodes     = 1
         *
         * The operation cannot safely satisfy the replication requirement.
         */
        if (healthyNodes.size() < requiredReplicas) {

            throw new InsufficientHealthyNodesException(
                    requiredReplicas,
                    healthyNodes.size()
            );
        }


        /*
         * Rank all healthy nodes using Rendezvous Hashing.
         *
         * The highest-scoring nodes are preferred.
         *
         * We select only the number of nodes required by
         * the configured replication factor.
         */
        return rankNodesByPlacementScore(
                objectId,
                chunkNumber,
                healthyNodes
        ).stream()
                .limit(requiredReplicas)
                .map(NodeScore::node)
                .toList();
    }


    /**
     * Selects a destination node for repairing a missing replica.
     *
     * A repair operation copies an existing chunk to another node.
     * Therefore, we must avoid selecting a node that already appears
     * in existingReplicaNodeIds.
     *
     * Only currently healthy nodes are considered.
     *
     * If no suitable node exists, the method returns Optional.empty().
     *
     * @param objectId identifier of the object containing the chunk
     * @param chunkNumber position of the chunk within the object
     * @param existingReplicaNodeIds node IDs that must not be selected
     * @return the preferred repair destination, or an empty Optional
     */
    public Optional<StorageNodeProperties.Node> selectRepairTarget(
            UUID objectId,
            int chunkNumber,
            Set<String> existingReplicaNodeIds
    ) {

        /*
         * Start with healthy nodes.
         *
         * A repair target must be able to receive the new replica.
         */
        List<StorageNodeProperties.Node> healthyNodes =
                healthMonitor.getAvailableNodes();


        /*
         * Remove nodes that already appear in the supplied replica set.
         *
         * This prevents selecting an existing replica location
         * as the destination of another copy.
         */
        List<StorageNodeProperties.Node> eligibleNodes =
                healthyNodes.stream()
                        .filter(node ->
                                !existingReplicaNodeIds.contains(node.id())
                        )
                        .toList();


        /*
         * There is nowhere suitable to place the replica.
         *
         * Returning an empty Optional allows the repair worker
         * to try again during a later execution.
         */
        if (eligibleNodes.isEmpty()) {
            return Optional.empty();
        }


        /*
         * Rank the remaining candidates using the same algorithm
         * used for initial chunk placement.
         *
         * Return the highest-scoring candidate.
         */
        return rankNodesByPlacementScore(
                objectId,
                chunkNumber,
                eligibleNodes
        ).stream()
                .map(NodeScore::node)
                .findFirst();
    }


    /**
     * Calculates the preferred storage nodes for a chunk,
     * regardless of their current health.
     *
     * This method intentionally considers every configured node.
     *
     * Why?
     *
     * Imagine that a chunk normally belongs on:
     *
     *     storage-node-1
     *     storage-node-3
     *
     * If node 1 temporarily goes offline, its preferred placement
     * should not change just because it is unhealthy.
     *
     * Excess-replica reconciliation uses this method to distinguish
     * temporary replacement replicas from the chunk's preferred replicas.
     *
     * @param objectId identifier of the object containing the chunk
     * @param chunkNumber position of the chunk within the object
     * @return the preferred storage nodes in descending score order
     */
    public List<StorageNodeProperties.Node> selectPreferredNodesForChunk(
            UUID objectId,
            int chunkNumber
    ) {

        // Validate the object and chunk identifiers.
        validateChunkIdentity(objectId, chunkNumber);


        /*
         * Retrieve every configured storage node.
         *
         * Unlike getAvailableNodes(), nodeProperties.nodes()
         * does not filter out unhealthy nodes.
         */
        List<StorageNodeProperties.Node> configuredNodes =
                nodeProperties.nodes();


        int requiredReplicas = nodeProperties.replicationFactor();


        /*
         * The configured cluster itself must be large enough
         * to satisfy the replication factor.
         *
         * A temporary node failure does not affect this check
         * because we are considering configured nodes, not healthy nodes.
         */
        if (configuredNodes.size() < requiredReplicas) {

            throw new IllegalStateException(
                    "Configured storage nodes are fewer than "
                            + "the replication factor."
            );
        }


        /*
         * Rank every configured node and select the highest-scoring ones.
         *
         * The result represents the deterministic preferred placement
         * for this chunk.
         */
        return rankNodesByPlacementScore(
                objectId,
                chunkNumber,
                configuredNodes
        ).stream()
                .limit(requiredReplicas)
                .map(NodeScore::node)
                .toList();
    }


    /**
     * Ranks the supplied storage nodes using Rendezvous Hashing.
     *
     * Each node receives a score calculated from:
     *
     *     objectId:chunkNumber:nodeId
     *
     * Nodes are sorted by:
     *
     * 1. Highest score first.
     * 2. Node ID alphabetically when two scores are equal.
     *
     * The second condition provides deterministic tie-breaking.
     *
     * This method does not decide whether nodes are healthy.
     * The calling method is responsible for supplying the correct
     * list of nodes.
     *
     * @param objectId identifier of the object
     * @param chunkNumber number of the chunk
     * @param nodes storage nodes that should be ranked
     * @return nodes ranked from highest to lowest placement score
     */
    private List<NodeScore> rankNodesByPlacementScore(
            UUID objectId,
            int chunkNumber,
            List<StorageNodeProperties.Node> nodes
    ) {

        /*
         * Calculate one score for every supplied node.
         *
         * NodeScore keeps the original node together with
         * the score calculated for that node.
         */
        List<NodeScore> scoredNodes = nodes.stream()
                .map(node -> new NodeScore(
                        node,
                        calculatePlacementScore(
                                objectId,
                                chunkNumber,
                                node.id()
                        )
                ))
                .toList();


        /*
         * Sort by descending score.
         *
         * Comparator.reversed() puts the highest score first.
         *
         * If two nodes receive the same score, compare their IDs
         * to ensure that the result is deterministic.
         */
        return scoredNodes.stream()
                .sorted(
                        Comparator.comparing(NodeScore::score)
                                .reversed()
                                .thenComparing(
                                        result -> result.node().id()
                                )
                )
                .toList();
    }


    /**
     * Calculates the deterministic placement score for one node.
     *
     * SHA-256 converts the object ID, chunk number and node ID
     * into a fixed-length hash.
     *
     * The resulting hash is interpreted as a positive integer.
     *
     * A larger integer represents a higher placement score.
     *
     * IMPORTANT:
     *
     * This is a placement score, not an encryption mechanism
     * or a security credential.
     *
     * @param objectId identifier of the object
     * @param chunkNumber number of the chunk
     * @param nodeId identifier of the storage node
     * @return positive integer representing the placement score
     */
    private BigInteger calculatePlacementScore(
            UUID objectId,
            int chunkNumber,
            String nodeId
    ) {

        try {

            // Create the SHA-256 digest calculator.
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");


            /*
             * Construct a unique input for this object, chunk and node.
             *
             * Example:
             *
             *     123e4567-e89b-12d3-a456-426614174000:1:storage-node-1
             */
            String placementKey =
                    objectId + ":" + chunkNumber + ":" + nodeId;


            /*
             * Convert the placement key into UTF-8 bytes
             * and calculate its SHA-256 hash.
             */
            byte[] hash = sha256.digest(
                    placementKey.getBytes(StandardCharsets.UTF_8)
            );


            /*
             * Convert the hash bytes into a positive BigInteger.
             *
             * The leading argument 1 tells BigInteger to interpret
             * the byte array as a positive number.
             */
            return new BigInteger(1, hash);

        } catch (NoSuchAlgorithmException exception) {

            /*
             * SHA-256 is required by the Java platform.
             *
             * If it is unavailable, placement cannot continue.
             */
            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable.",
                    exception
            );
        }
    }


    /**
     * Validates the identity of a chunk before calculating placement.
     *
     * Every chunk must belong to an object, and chunk numbering
     * starts at 1.
     *
     * @param objectId identifier of the object
     * @param chunkNumber number of the chunk
     */
    private void validateChunkIdentity(
            UUID objectId,
            int chunkNumber
    ) {

        // An object ID is required to identify the chunk.
        if (objectId == null) {

            throw new IllegalArgumentException(
                    "Object ID cannot be null."
            );
        }


        // Chunk numbers start at 1, not 0.
        if (chunkNumber < 1) {

            throw new IllegalArgumentException(
                    "Chunk number must be greater than zero."
            );
        }
    }


    /**
     * Holds a storage node together with its calculated placement score.
     *
     * This is a small internal data structure used only while
     * ranking nodes.
     *
     * It is not stored in PostgreSQL and is not exposed through an API.
     */
    private record NodeScore(
            StorageNodeProperties.Node node,
            BigInteger score
    ) {
    }
}