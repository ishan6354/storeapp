package com.stranger.application.service.records;

import com.stranger.application.domain.ChunkAvailabilityStatus;

import java.util.List;
import java.util.UUID;

// Contains the result of evaluating the availability of a logical chunk.
public record ChunkAvailabilityAssessment(

        UUID objectId,

        int chunkNumber,

        ChunkAvailabilityStatus status,

        int availableReplicas,

        int requiredReplicas,

        List<String> healthyReplicaNodes,

        List<String> unavailableReplicaNodes

) {
}
