package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.exception.InsufficientHealthyNodesException;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

@Service
@RequiredArgsConstructor
public class ChunkPlacementService {

    private final StorageNodeProperties nodeProperties;
    private final StorageNodeHealthMonitor healthMonitor;

    public List<StorageNodeProperties.Node> selectNodesForChunk(
            UUID objectId,
            int chunkNumber
    ) {

        // Validate the chunk identification.
        if (objectId == null) {
            throw new IllegalArgumentException(
                    "Object ID cannot be null."
            );
        }

        if (chunkNumber < 1) {
            throw new IllegalArgumentException(
                    "Chunk number must be greater than zero."
            );
        }

        // Retrieve only the nodes whose latest health checks succeeded.
        List<StorageNodeProperties.Node> availableNodes =
                healthMonitor.getAvailableNodes();

        int requiredReplicas = nodeProperties.replicationFactor();

        // Ensure we have enough distinct healthy nodes for replication.
        if (availableNodes.size() < requiredReplicas) {
            throw new InsufficientHealthyNodesException(
                    requiredReplicas,
                    availableNodes.size()
            );
        }

        // Calculate a deterministic placement score for every healthy node.
        List<NodeScore> scoredNodes = availableNodes.stream()
                .map(node -> new NodeScore(
                        node,
                        calculateScore(
                                objectId,
                                chunkNumber,
                                node.id()
                        )
                ))
                .toList();

        // Rank nodes by their scores, highest first.
        List<NodeScore> rankedNodes = scoredNodes.stream()
                .sorted(
                        Comparator.comparing(NodeScore::score)
                                .reversed()
                                .thenComparing(
                                        result -> result.node().id()
                                )
                )
                .toList();

        // Select the required number of distinct storage nodes.
        return rankedNodes.stream()
                .limit(requiredReplicas)
                .map(NodeScore::node)
                .toList();
    }


    public Optional<StorageNodeProperties.Node> selectRepairTarget(
            UUID objectId,
            int chunkNumber,
            Set<String> existingReplicaNodeIds
    ) {

        // Retrieve only nodes that are currently healthy.
        List<StorageNodeProperties.Node> availableNodes =
                healthMonitor.getAvailableNodes();

        // Exclude nodes that already have an available copy.
        // We only want to choose a new destination.
        List<StorageNodeProperties.Node> candidates =
                availableNodes.stream()
                        .filter(node ->
                                !existingReplicaNodeIds.contains(node.id())
                        )
                        .toList();

        // If no suitable destination exists, repair must wait.
        if (candidates.isEmpty()) {
            return Optional.empty();
        }

        // Reuse the same Rendezvous Hashing algorithm used for
        // the original placement of this chunk.
        return candidates.stream()
                .map(node -> new NodeScore(
                        node,
                        calculateScore(objectId, chunkNumber, node.id())
                ))
                .sorted(
                        Comparator.comparing(NodeScore::score)
                                .reversed()
                                .thenComparing(result -> result.node().id())
                )
                .map(NodeScore::node)
                .findFirst();
    }

    private BigInteger calculateScore(
            UUID objectId,
            int chunkNumber,
            String nodeId
    ) {

        try {
            // SHA-256 provides a deterministic placement score.
            MessageDigest digest = MessageDigest.getInstance("SHA-256");

            // Combine object ID, chunk number and node ID.
            String key = objectId
                    + ":" + chunkNumber
                    + ":" + nodeId;

            byte[] hash = digest.digest(
                    key.getBytes(StandardCharsets.UTF_8)
            );

            // Interpret the hash as a positive integer for ranking.
            return new BigInteger(1, hash);

        } catch (NoSuchAlgorithmException exception) {

            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable.",
                    exception
            );
        }
    }

    /**
     * Returns the deterministic preferred nodes for a chunk,
     * regardless of their current health.
     *
     * This is used by excess-replica reconciliation.
     *
     * Unlike selectNodesForChunk(), this method considers every
     * configured node, not just currently healthy nodes.
     */
    public List<StorageNodeProperties.Node> selectPreferredNodesForChunk(
            UUID objectId,
            int chunkNumber
    ) {

        // Validate the chunk identification.
        if (objectId == null) {
            throw new IllegalArgumentException(
                    "Object ID cannot be null."
            );
        }

        if (chunkNumber < 1) {
            throw new IllegalArgumentException(
                    "Chunk number must be greater than zero."
            );
        }

        // Get all configured storage nodes, including unhealthy nodes.
        List<StorageNodeProperties.Node> configuredNodes =
                nodeProperties.nodes();

        int requiredReplicas = nodeProperties.replicationFactor();

        // Ensure the configured cluster can satisfy the replication factor.
        if (configuredNodes.size() < requiredReplicas) {
            throw new IllegalStateException(
                    "Configured storage nodes are fewer than the replication factor."
            );
        }

        // Calculate deterministic placement scores for all configured nodes.
        return configuredNodes.stream()
                .map(node -> new NodeScore(
                        node,
                        calculateScore(
                                objectId,
                                chunkNumber,
                                node.id()
                        )
                ))
                .sorted(
                        Comparator.comparing(NodeScore::score)
                                .reversed()
                                .thenComparing(
                                        result -> result.node().id()
                                )
                )
                .limit(requiredReplicas)
                .map(NodeScore::node)
                .toList();
    }

    // Stores a node alongside its placement score.
    private record NodeScore(
            StorageNodeProperties.Node node,
            BigInteger score
    ) {
    }
}