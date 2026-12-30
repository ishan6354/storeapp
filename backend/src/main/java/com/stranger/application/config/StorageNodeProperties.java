package com.stranger.application.config;

// Tells Spring Boot to populate this record from application configuration.
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashSet;
import java.util.List;
import java.util.Set;


/**
 * Holds the configuration of all storage nodes known to the coordinator.
 *
 * WHY THIS CLASS EXISTS
 *
 * StoreApp stores object chunks across multiple storage nodes.
 *
 * The coordinator needs to know:
 *
 * 1. Which storage nodes exist.
 * 2. How to contact each storage node.
 * 3. How many copies of every chunk must be maintained.
 *
 * This record provides that configuration to the rest of the application.
 *
 *
 * CONFIGURATION EXAMPLE
 *
 * storeapp:
 *   nodes:
 *     - id: storage-node-1
 *       base-url: http://localhost:8081
 *
 *     - id: storage-node-2
 *       base-url: http://localhost:8082
 *
 *   replication-factor: 2
 *
 *
 * VALIDATION
 *
 * The constructor checks the configuration during application startup.
 *
 * It ensures:
 *
 * - At least one storage node is configured.
 * - The node list cannot be modified after construction.
 * - The replication factor is valid.
 * - Every node has a non-empty ID.
 * - Every node has a non-empty base URL.
 * - No two nodes share the same ID.
 *
 *
 * IMMUTABILITY
 *
 * This is a Java record, so its components cannot be reassigned
 * after construction.
 *
 * List.copyOf() also prevents callers from modifying the node list.
 *
 * The nested Node record represents an individual storage node.
 *
 * @param nodes all storage nodes configured for this StoreApp coordinator
 * @param replicationFactor required number of copies of every chunk
 */
@ConfigurationProperties(prefix = "storeapp")
public record StorageNodeProperties(

        /*
         * Complete list of storage nodes known to the coordinator.
         *
         * Each entry contains:
         * - A unique node identifier.
         * - The node's base HTTP URL.
         */
        List<Node> nodes,


        /*
         * Number of distinct storage nodes that should contain
         * a copy of every chunk.
         *
         * Example:
         *
         * replicationFactor = 2
         *
         * Every chunk should have two physical copies
         * on two distinct storage nodes.
         */
        int replicationFactor

) {

    /**
     * Validates the storage-node configuration.
     *
     * This is a compact canonical constructor.
     *
     * Java automatically assigns the constructor parameters
     * to their corresponding record components after this
     * constructor body finishes successfully.
     *
     * If any configuration rule is violated, application
     * initialization fails with an IllegalArgumentException.
     */
    public StorageNodeProperties {

        // ========================================================
        // 1. VALIDATE THE STORAGE-NODE LIST
        // ========================================================

        /*
         * The coordinator must know about at least one storage node.
         *
         * Without a configured node, it cannot store or retrieve
         * distributed object chunks.
         */
        if (nodes == null || nodes.isEmpty()) {

            throw new IllegalArgumentException(
                    "At least one storage node must be configured."
            );
        }


        /*
         * Create an immutable copy of the configured node list.
         *
         * List.copyOf() prevents other application components
         * from adding, removing or replacing nodes through this list.
         *
         * This avoids accidental modification of cluster configuration
         * after the application has started.
         */
        nodes = List.copyOf(nodes);


        // ========================================================
        // 2. VALIDATE THE REPLICATION FACTOR
        // ========================================================

        /*
         * The replication factor must satisfy two conditions:
         *
         * Minimum: 1
         * Maximum: number of configured storage nodes
         *
         * For example:
         *
         * Configured nodes = 3
         * Valid replication factors = 1, 2 or 3
         *
         * A replication factor of 4 is impossible because
         * we cannot place four distinct copies on three nodes.
         */
        if (replicationFactor < 1
                || replicationFactor > nodes.size()) {

            throw new IllegalArgumentException(
                    "Replication factor must be between 1 "
                            + "and the number of configured nodes."
            );
        }


        // ========================================================
        // 3. VALIDATE STORAGE-NODE IDENTITIES
        // ========================================================

        /*
         * Keep track of node IDs that have already been encountered.
         *
         * A Set is useful because it does not allow duplicate values.
         *
         * We use it to detect two configured nodes with the same ID.
         */
        Set<String> nodeIds = new HashSet<>();


        /*
         * Validate every configured storage node independently.
         */
        for (Node node : nodes) {

            // ----------------------------------------------------
            // Validate the node ID
            // ----------------------------------------------------

            /*
             * Every storage node must have an identity.
             *
             * Null or blank IDs are rejected because other
             * application components use these IDs to identify nodes.
             */
            if (node.id() == null || node.id().isBlank()) {

                throw new IllegalArgumentException(
                        "Storage node ID cannot be empty."
                );
            }


            // ----------------------------------------------------
            // Validate the node URL
            // ----------------------------------------------------

            /*
             * Every storage node needs a base URL so that the
             * coordinator can communicate with it over HTTP.
             *
             * Reject null or blank URLs.
             */
            if (node.baseUrl() == null || node.baseUrl().isBlank()) {

                throw new IllegalArgumentException(
                        "Storage node URL cannot be empty."
                );
            }


            // ----------------------------------------------------
            // Check for duplicate node IDs
            // ----------------------------------------------------

            /*
             * Set.add() returns:
             *
             * true  -> The ID was not previously present.
             * false -> The ID already existed.
             *
             * Duplicate IDs are rejected because the coordinator
             * must be able to identify each storage node unambiguously.
             */
            if (!nodeIds.add(node.id())) {

                throw new IllegalArgumentException(
                        "Duplicate storage node ID: " + node.id()
                );
            }
        }
    }


    /**
     * Represents one individual storage node.
     *
     * Every configured node has:
     *
     * - An ID used internally by the coordinator.
     * - A base URL used for HTTP communication.
     *
     * Example:
     *
     * id      = storage-node-1
     * baseUrl = http://localhost:8081
     *
     * This is also a Java record, so Java automatically generates
     * its constructor and accessor methods.
     *
     * @param id unique identifier of this storage node
     * @param baseUrl base HTTP URL used to contact this node
     */
    public record Node(

            // Unique identity used throughout the coordinator.
            String id,

            // Base address of the storage-node HTTP server.
            String baseUrl

    ) {
    }
}