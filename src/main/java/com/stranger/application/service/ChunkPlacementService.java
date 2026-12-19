package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import org.springframework.stereotype.Service;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

@Service
public class ChunkPlacementService {

    private final StorageNodeProperties nodeProperties;

    public ChunkPlacementService(
            StorageNodeProperties nodeProperties
    ) {
        this.nodeProperties = nodeProperties;
    }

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

        // Calculate a placement score for every configured node.
        List<NodeScore> scoredNodes = nodeProperties.nodes()
                .stream()
                .map(node -> new NodeScore(
                        node,
                        calculateScore(objectId, chunkNumber, node.id())
                ))
                .toList();

        // Sort nodes by their scores in descending order.
        // The highest-scoring nodes are selected first.
        List<NodeScore> rankedNodes = scoredNodes.stream()
                .sorted(
                        Comparator.comparing(NodeScore::score)
                                .reversed()
                                .thenComparing(
                                        result -> result.node().id()
                                )
                )
                .toList();

        // Select as many distinct nodes as the replication factor requires.
        return rankedNodes.stream()
                .limit(nodeProperties.replicationFactor())
                .map(NodeScore::node)
                .toList();
    }

    private BigInteger calculateScore(
            UUID objectId,
            int chunkNumber,
            String nodeId
    ) {

        try {
            // SHA-256 produces a deterministic score for the same inputs.
            MessageDigest digest = MessageDigest.getInstance("SHA-256");

            // Combine object identity, chunk identity and node identity.
            String key = objectId
                    + ":" + chunkNumber
                    + ":" + nodeId;

            byte[] hash = digest.digest(
                    key.getBytes(StandardCharsets.UTF_8)
            );

            // Interpret the hash as a positive integer for comparison.
            return new BigInteger(1, hash);

        } catch (NoSuchAlgorithmException exception) {

            // SHA-256 is available in standard Java runtimes.
            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable.",
                    exception
            );
        }
    }

    // Holds a storage node and its calculated placement score.
    private record NodeScore(
            StorageNodeProperties.Node node,
            BigInteger score
    ) {
    }
}
