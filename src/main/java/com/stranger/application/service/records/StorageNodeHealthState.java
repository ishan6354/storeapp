package com.stranger.application.service.records;

import java.time.Instant;

// Represents the coordinator's latest knowledge of a storage node.
public record StorageNodeHealthState(

        String nodeId,

        // True when the latest health check succeeded.
        boolean available,

        // Time when the coordinator last checked this node.
        Instant lastCheckedAt,

        // Explains why a node is unavailable, if applicable.
        String detail

) {
}
