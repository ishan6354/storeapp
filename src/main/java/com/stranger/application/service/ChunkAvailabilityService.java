package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.ChunkAvailabilityStatus;
import com.stranger.application.domain.ChunkReplicaStatus;
import com.stranger.application.domain.ObjectChunkReplica;

import com.stranger.application.repository.ObjectChunkReplicaRepository;

import com.stranger.application.service.records.ChunkAvailabilityAssessment;
import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ChunkAvailabilityService {

    private final ObjectChunkReplicaRepository replicaRepository;

    private final StorageNodeHealthMonitor healthMonitor;

    private final StorageNodeProperties nodeProperties;

    public ChunkAvailabilityAssessment assess(
            UUID objectId,
            int chunkNumber
    ) {

        // Retrieve every recorded physical copy of this chunk.
        List<ObjectChunkReplica> replicas =
                replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                        objectId,
                        chunkNumber
                );

        // Retrieve nodes whose latest health information is available in Redis.
        Set<String> healthyNodeIds =
                healthMonitor.getAvailableNodes()
                        .stream()
                        .map(StorageNodeProperties.Node::id)
                        .collect(Collectors.toSet());

        // Only replicas recorded as AVAILABLE can be considered sources.
        List<ObjectChunkReplica> availableReplicas =
                replicas.stream()
                        .filter(replica ->
                                replica.getStatus() == ChunkReplicaStatus.AVAILABLE
                        )
                        .toList();

        // Separate currently healthy replicas from unavailable ones.
        List<String> healthyReplicaNodes =
                availableReplicas.stream()
                        .filter(replica ->
                                healthyNodeIds.contains(
                                        replica.getId().getNodeId()
                                )
                        )
                        .map(replica -> replica.getId().getNodeId())
                        .toList();

        List<String> unavailableReplicaNodes =
                availableReplicas.stream()
                        .filter(replica ->
                                !healthyNodeIds.contains(
                                        replica.getId().getNodeId()
                                )
                        )
                        .map(replica -> replica.getId().getNodeId())
                        .toList();

        int availableCount = healthyReplicaNodes.size();

        int requiredReplicas = nodeProperties.replicationFactor();

        // Determine the current availability state.
        ChunkAvailabilityStatus status;

        if (availableCount >= requiredReplicas) {

            status = ChunkAvailabilityStatus.HEALTHY;

        } else if (availableCount > 0) {

            status = ChunkAvailabilityStatus.DEGRADED;

        } else if (!unavailableReplicaNodes.isEmpty()) {

            status = ChunkAvailabilityStatus.TEMPORARILY_UNAVAILABLE;

        } else {

            // No replica is currently confirmed as AVAILABLE.
            // Further investigation is needed before declaring data lost.
            status = ChunkAvailabilityStatus.NO_VERIFIED_COPY;
        }

        return new ChunkAvailabilityAssessment(
                objectId,
                chunkNumber,
                status,
                availableCount,
                requiredReplicas,
                healthyReplicaNodes,
                unavailableReplicaNodes
        );
    }
}
