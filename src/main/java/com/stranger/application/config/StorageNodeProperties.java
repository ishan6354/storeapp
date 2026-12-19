package com.stranger.application.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

@ConfigurationProperties(prefix = "storeapp")
public record StorageNodeProperties(

        // All storage nodes known to the coordinator.
        List<Node> nodes,

        // Number of copies required for every chunk.
        int replicationFactor

) {

    public StorageNodeProperties {

        // Ensure the node configuration is present.
        if (nodes == null || nodes.isEmpty()) {
            throw new IllegalArgumentException(
                    "At least one storage node must be configured."
            );
        }

        // Make the configured list immutable.
        nodes = List.copyOf(nodes);

        // Replication cannot exceed the number of available nodes.
        if (replicationFactor < 1 || replicationFactor > nodes.size()) {
            throw new IllegalArgumentException(
                    "Replication factor must be between 1 and the number of configured nodes."
            );
        }

        // Every storage node must have a unique identity.
        Set<String> nodeIds = new HashSet<>();

        for (Node node : nodes) {

            if (node.id() == null || node.id().isBlank()) {
                throw new IllegalArgumentException(
                        "Storage node ID cannot be empty."
                );
            }

            if (node.baseUrl() == null || node.baseUrl().isBlank()) {
                throw new IllegalArgumentException(
                        "Storage node URL cannot be empty."
                );
            }

            if (!nodeIds.add(node.id())) {
                throw new IllegalArgumentException(
                        "Duplicate storage node ID: " + node.id()
                );
            }
        }
    }

    // Represents one storage-node configuration.
    public record Node(
            String id,
            String baseUrl
    ) {
    }
}