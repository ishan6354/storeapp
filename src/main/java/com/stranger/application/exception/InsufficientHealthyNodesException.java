package com.stranger.application.exception;


/**
 * Indicates that the coordinator does not have enough healthy
 * storage nodes to satisfy the configured replication factor.
 *
 * WHY THIS EXCEPTION EXISTS
 *
 * StoreApp stores multiple copies of every distributed chunk.
 *
 * The number of required copies is controlled by the
 * replication-factor configuration.
 *
 * Before placing a chunk, ChunkPlacementService checks how many
 * storage nodes are currently healthy.
 *
 * If the number of healthy nodes is smaller than the required
 * replication factor, the coordinator cannot safely complete
 * the requested placement.
 *
 * EXAMPLE
 *
 * Required replicas:  2
 * Healthy nodes:      1
 *
 * In this situation, storing only one copy would violate the
 * configured replication requirement.
 *
 * The coordinator therefore throws this exception instead.
 *
 * EXCEPTION MESSAGE
 *
 * The message contains:
 *
 * - The number of storage nodes required.
 * - The number of storage nodes currently available.
 *
 * This helps developers understand why placement failed.
 *
 * This extends RuntimeException because insufficient healthy
 * nodes is an application-level failure that callers may handle
 * without declaring a checked exception.
 */
public class InsufficientHealthyNodesException extends RuntimeException {

    /**
     * Creates an exception describing the storage-node shortage.
     *
     * @param requiredNodes number of healthy nodes needed
     * @param availableNodes number of healthy nodes currently available
     */
    public InsufficientHealthyNodesException(
            int requiredNodes,
            int availableNodes
    ) {

        /*
         * Store the explanation as the exception message.
         *
         * RuntimeException retains this message, allowing callers
         * and logs to display it through getMessage().
         */
        super(
                "Insufficient healthy storage nodes. Required: "
                        + requiredNodes
                        + ", available: "
                        + availableNodes
        );
    }
}