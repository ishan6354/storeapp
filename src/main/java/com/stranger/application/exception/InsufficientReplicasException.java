package com.stranger.application.exception;

import java.util.List;
import java.util.UUID;

// Raised when a chunk cannot obtain its required number of replicas.
public class InsufficientReplicasException extends RuntimeException {

    public InsufficientReplicasException(
            UUID objectId,
            int chunkNumber,
            int requiredReplicas,
            int availableReplicas,
            List<String> failedNodes
    ) {

        super(
                "Could not achieve the required replication factor for object "
                        + objectId
                        + ", chunk "
                        + chunkNumber
                        + ". Required: "
                        + requiredReplicas
                        + ", available: "
                        + availableReplicas
                        + ", failed nodes: "
                        + failedNodes
        );
    }
}
