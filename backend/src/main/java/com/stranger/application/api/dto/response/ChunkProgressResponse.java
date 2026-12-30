package com.stranger.application.api.dto.response;

import com.stranger.application.api.dto.ChunkDistributionState;

import java.util.List;

// Represents the upload and distribution progress of one chunk.
public record ChunkProgressResponse(

        int partNumber,

        boolean received,

        long sizeBytes,

        int successfulReplicas,

        int requiredReplicas,

        ChunkDistributionState distributionStatus,

        List<ReplicaProgressResponse> replicas

) {
}
