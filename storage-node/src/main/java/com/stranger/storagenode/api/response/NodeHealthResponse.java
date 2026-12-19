package com.stranger.storagenode.api.response;

import java.time.Instant;

// Represents the current health information of a storage node.
public record NodeHealthResponse(
        String nodeId,
        String status,
        Instant timestamp
) {
}
