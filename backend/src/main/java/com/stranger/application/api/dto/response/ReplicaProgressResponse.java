package com.stranger.application.api.dto.response;

import com.stranger.application.domain.ChunkReplicaStatus;

// Information about one physical copy of a chunk.
public record ReplicaProgressResponse(
        String nodeId,
        ChunkReplicaStatus status
) {
}