package com.stranger.application.exception;

// Raised when too few healthy storage nodes are available
// to satisfy the configured replication factor.
public class InsufficientHealthyNodesException extends RuntimeException {

    public InsufficientHealthyNodesException(
            int requiredNodes,
            int availableNodes
    ) {
        super(
                "Insufficient healthy storage nodes. Required: "
                        + requiredNodes
                        + ", available: "
                        + availableNodes
        );
    }
}
