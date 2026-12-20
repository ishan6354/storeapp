package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.ChunkAvailabilityStatus;
import com.stranger.application.domain.ChunkReplicaStatus;
import com.stranger.application.domain.ObjectChunk;
import com.stranger.application.domain.ObjectChunkReplica;

import com.stranger.application.repository.ObjectChunkReplicaRepository;

import com.stranger.application.repository.ObjectChunkRepository;
import com.stranger.application.service.records.ChunkAvailabilityAssessment;
import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ChunkAvailabilityService {

    private final ObjectChunkReplicaRepository replicaRepository;

    private final StorageNodeHealthMonitor healthMonitor;

    private final StorageNodeProperties nodeProperties;

    private final ObjectChunkRepository chunkRepository;


    public ChunkAvailabilityAssessment assess(
            UUID objectId,
            int chunkNumber
    ) {

        // Retrieve every recorded replica for this logical chunk.
        List<ObjectChunkReplica> replicas =
                replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                        objectId,
                        chunkNumber
                );

        int requiredReplicas = nodeProperties.replicationFactor();

        // Get the IDs of storage nodes currently reported healthy by Redis.
        Set<String> healthyNodeIds = healthMonitor.getAvailableNodes()
                .stream()
                .map(StorageNodeProperties.Node::id)
                .collect(Collectors.toSet());

        // Identify replicas that are AVAILABLE on healthy nodes.
        List<String> healthyReplicaNodes = replicas.stream()
                .filter(replica ->
                        replica.getStatus() == ChunkReplicaStatus.AVAILABLE
                )
                .filter(replica ->
                        healthyNodeIds.contains(replica.getId().getNodeId())
                )
                .map(replica -> replica.getId().getNodeId())
                .toList();

        // Identify replicas recorded as AVAILABLE but hosted on unhealthy nodes.
        List<String> unavailableReplicaNodes = replicas.stream()
                .filter(replica ->
                        replica.getStatus() == ChunkReplicaStatus.AVAILABLE
                )
                .filter(replica ->
                        !healthyNodeIds.contains(replica.getId().getNodeId())
                )
                .map(replica -> replica.getId().getNodeId())
                .toList();

        // Check whether every recorded replica has been positively
        // confirmed missing or corrupt.
        boolean allReplicasConfirmedUnusable =
                !replicas.isEmpty()
                        && replicas.stream().allMatch(replica ->
                        replica.getStatus() == ChunkReplicaStatus.MISSING
                                || replica.getStatus() == ChunkReplicaStatus.CORRUPT
                );

        ChunkAvailabilityStatus status;

        if (healthyReplicaNodes.size() >= requiredReplicas) {

            status = ChunkAvailabilityStatus.HEALTHY;

        } else if (!healthyReplicaNodes.isEmpty()) {

            status = ChunkAvailabilityStatus.DEGRADED;

        } else if (!unavailableReplicaNodes.isEmpty()) {

            status = ChunkAvailabilityStatus.TEMPORARILY_UNAVAILABLE;

        } else if (allReplicasConfirmedUnusable) {

            status = ChunkAvailabilityStatus.CONFIRMED_LOSS;

        } else {

            status = ChunkAvailabilityStatus.NO_VERIFIED_COPY;
        }

        return new ChunkAvailabilityAssessment(
                objectId,
                chunkNumber,
                status,
                healthyReplicaNodes.size(),
                requiredReplicas,
                healthyReplicaNodes,
                unavailableReplicaNodes
        );
    }

    public ObjectAvailabilityAssessment assessObject(UUID objectId) {

        // Retrieve all logical chunks belonging to this object.
        List<ObjectChunk> chunks =
                chunkRepository.findAllById_ObjectIdOrderById_ChunkNumber(
                        objectId
                );

        // An active distributed object should have chunk metadata.
        if (chunks.isEmpty()) {
            throw new IllegalStateException(
                    "No chunk metadata found for object: " + objectId
            );
        }

        // Retrieve all replica records for the object in one database query.
        List<ObjectChunkReplica> allReplicas =
                replicaRepository.findAllById_ObjectId(objectId);

        // Group replica records by chunk number to avoid querying PostgreSQL
        // separately for every individual chunk.
        Map<Integer, List<ObjectChunkReplica>> replicasByChunk =
                allReplicas.stream().collect(
                        Collectors.groupingBy(
                                replica -> replica.getId().getChunkNumber()
                        )
                );

        // Retrieve healthy node IDs once for the entire assessment.
        Set<String> healthyNodeIds = healthMonitor.getAvailableNodes()
                .stream()
                .map(StorageNodeProperties.Node::id)
                .collect(Collectors.toSet());

        // Assess each chunk using the existing chunk-level classification logic.
        List<ChunkAvailabilityAssessment> assessments = new ArrayList<>();

        for (ObjectChunk chunk : chunks) {

            int chunkNumber = chunk.getId().getChunkNumber();

            List<ObjectChunkReplica> replicas =
                    replicasByChunk.getOrDefault(chunkNumber, List.of());

            assessments.add(
                    assessChunk(
                            objectId,
                            chunkNumber,
                            replicas,
                            healthyNodeIds
                    )
            );
        }

        // Count chunks belonging to each availability category.
        int healthyChunks = countChunks(
                assessments,
                ChunkAvailabilityStatus.HEALTHY
        );

        int degradedChunks = countChunks(
                assessments,
                ChunkAvailabilityStatus.DEGRADED
        );

        int temporarilyUnavailableChunks = countChunks(
                assessments,
                ChunkAvailabilityStatus.TEMPORARILY_UNAVAILABLE
        );

        int noVerifiedCopyChunks = countChunks(
                assessments,
                ChunkAvailabilityStatus.NO_VERIFIED_COPY
        );

        int confirmedLostChunks = countChunks(
                assessments,
                ChunkAvailabilityStatus.CONFIRMED_LOSS
        );

        // Determine the overall availability of the object.
        ObjectAvailabilityStatus objectStatus;

        if (confirmedLostChunks > 0) {

            // One permanently unavailable chunk makes the complete object
            // impossible to reconstruct from its recorded replicas.
            objectStatus = ObjectAvailabilityStatus.CONFIRMED_LOSS;

        } else if (temporarilyUnavailableChunks > 0) {

            objectStatus = ObjectAvailabilityStatus.TEMPORARILY_UNAVAILABLE;

        } else if (noVerifiedCopyChunks > 0) {

            objectStatus = ObjectAvailabilityStatus.NO_VERIFIED_COPY;

        } else if (degradedChunks > 0) {

            objectStatus = ObjectAvailabilityStatus.DEGRADED;

        } else {

            objectStatus = ObjectAvailabilityStatus.HEALTHY;
        }

        return new ObjectAvailabilityAssessment(
                objectId,
                objectStatus,
                chunks.size(),
                healthyChunks,
                degradedChunks,
                temporarilyUnavailableChunks,
                noVerifiedCopyChunks,
                confirmedLostChunks,
                assessments
        );
    }

    private ChunkAvailabilityAssessment assessChunk(
            UUID objectId,
            int chunkNumber,
            List<ObjectChunkReplica> replicas,
            Set<String> healthyNodeIds
    ) {

        int requiredReplicas = nodeProperties.replicationFactor();

        List<String> healthyReplicaNodes = replicas.stream()
                .filter(replica ->
                        replica.getStatus() == ChunkReplicaStatus.AVAILABLE
                )
                .filter(replica ->
                        healthyNodeIds.contains(replica.getId().getNodeId())
                )
                .map(replica -> replica.getId().getNodeId())
                .toList();

        List<String> unavailableReplicaNodes = replicas.stream()
                .filter(replica ->
                        replica.getStatus() == ChunkReplicaStatus.AVAILABLE
                )
                .filter(replica ->
                        !healthyNodeIds.contains(replica.getId().getNodeId())
                )
                .map(replica -> replica.getId().getNodeId())
                .toList();

        boolean allReplicasConfirmedUnusable =
                !replicas.isEmpty()
                        && replicas.stream().allMatch(replica ->
                        replica.getStatus() == ChunkReplicaStatus.MISSING
                                || replica.getStatus() == ChunkReplicaStatus.CORRUPT
                );

        ChunkAvailabilityStatus status;

        if (healthyReplicaNodes.size() >= requiredReplicas) {

            status = ChunkAvailabilityStatus.HEALTHY;

        } else if (!healthyReplicaNodes.isEmpty()) {

            status = ChunkAvailabilityStatus.DEGRADED;

        } else if (!unavailableReplicaNodes.isEmpty()) {

            status = ChunkAvailabilityStatus.TEMPORARILY_UNAVAILABLE;

        } else if (allReplicasConfirmedUnusable) {

            status = ChunkAvailabilityStatus.CONFIRMED_LOSS;

        } else {

            status = ChunkAvailabilityStatus.NO_VERIFIED_COPY;
        }

        return new ChunkAvailabilityAssessment(
                objectId,
                chunkNumber,
                status,
                healthyReplicaNodes.size(),
                requiredReplicas,
                healthyReplicaNodes,
                unavailableReplicaNodes
        );
    }

    private int countChunks(
            List<ChunkAvailabilityAssessment> assessments,
            ChunkAvailabilityStatus status
    ) {

        return Math.toIntExact(
                assessments.stream()
                        .filter(assessment -> assessment.status() == status)
                        .count()
        );
    }
}
