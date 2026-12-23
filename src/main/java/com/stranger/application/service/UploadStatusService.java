package com.stranger.application.service;

import com.stranger.application.api.dto.ChunkDistributionState;


import com.stranger.application.api.dto.response.ChunkProgressResponse;
import com.stranger.application.api.dto.response.ReplicaProgressResponse;
import com.stranger.application.api.dto.response.UploadStatusResponse;
import com.stranger.application.domain.*;

import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.ObjectChunkRepository;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadPartRepository;

import com.stranger.application.config.StorageNodeProperties;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class UploadStatusService {

    private final UploadSessionService sessionService;

    private final StoredObjectRepository objectRepository;
    private final UploadPartRepository partRepository;
    private final ObjectChunkReplicaRepository replicaRepository;

    private final StorageNodeProperties nodeProperties;

    private final ObjectChunkRepository chunkRepository;

    @Transactional(readOnly = true)
    public UploadStatusResponse getStatus(
            UUID uploadId,
            UUID ownerId
    ) {

        // Retrieve the upload session.
        // Retrieve the session only when its associated object belongs to this user.
        UploadSession session =
                sessionService.getOwnedUploadSession(uploadId, ownerId);

        UUID objectId = session.getObjectId();

        // Retrieve the original object metadata.
        // Retrieve object metadata only when the authenticated user owns it.
        StoredObject object = objectRepository
                .findByIdAndOwnerId(objectId, ownerId)
                .orElseThrow(
                        () -> new ObjectNotFoundException(objectId)
                );

        // Retrieve uploaded-part records for unfinished sessions.
        List<UploadPart> uploadedParts =
                partRepository.findAllById_UploadIdOrderById_PartNumberAsc(
                        uploadId
                );

        // Completed sessions may have had their upload-part records removed.
        // Their logical chunk metadata remains in PostgreSQL.
        List<ObjectChunk> completedChunks =
                session.getStatus() == UploadStatus.COMPLETED
                        ? chunkRepository
                        .findAllById_ObjectIdOrderById_ChunkNumberAsc(objectId)
                        : List.of();

        // Retrieve the physical replicas already recorded for this object.
        List<ObjectChunkReplica> replicas =
                replicaRepository.findAllById_ObjectId(objectId);

        // Group replicas by chunk number.
        // This prevents repeatedly filtering the entire replica list.
        Map<Integer, List<ObjectChunkReplica>> replicasByChunk =
                replicas.stream().collect(
                        Collectors.groupingBy(
                                replica -> replica.getId().getChunkNumber()
                        )
                );

        // Index uploaded parts by their part number.
        Map<Integer, UploadPart> partsByNumber = new HashMap<>();

        // Index completed logical chunks by their original part number.
        Map<Integer, ObjectChunk> completedChunksByNumber = new HashMap<>();

        for (ObjectChunk chunk : completedChunks) {

            completedChunksByNumber.put(
                    chunk.getId().getChunkNumber(),
                    chunk
            );
        }

        for (UploadPart part : uploadedParts) {
            partsByNumber.put(part.getPartNumber(), part);
        }

        long receivedBytes;
        int receivedParts;

        if (session.getStatus() == UploadStatus.COMPLETED) {

            // Logical chunk metadata survives upload-part cleanup.
            receivedBytes = completedChunks.stream()
                    .mapToLong(ObjectChunk::getSizeBytes)
                    .sum();

            receivedParts = completedChunks.size();

        } else {

            // For unfinished uploads, part records remain authoritative.
            receivedBytes = uploadedParts.stream()
                    .mapToLong(UploadPart::getSizeBytes)
                    .sum();

            receivedParts = uploadedParts.size();
        }

        int totalParts = session.getTotalParts();

        int requiredReplicas = nodeProperties.replicationFactor();

        int distributedParts = 0;

        List<ChunkProgressResponse> chunkProgress = new ArrayList<>();

        // Build the status of every expected part, including missing ones.
        for (int partNumber = 1; partNumber <= totalParts; partNumber++) {

            UploadPart uploadedPart = partsByNumber.get(partNumber);
            ObjectChunk completedChunk =
                    completedChunksByNumber.get(partNumber);

            List<ObjectChunkReplica> chunkReplicas =
                    replicasByChunk.getOrDefault(
                            partNumber,
                            List.of()
                    );

            // A part that has not been received cannot be distributed.
            if (uploadedPart == null && completedChunk == null) {

                chunkProgress.add(
                        new ChunkProgressResponse(
                                partNumber,
                                false,
                                0,
                                0,
                                requiredReplicas,
                                ChunkDistributionState.NOT_UPLOADED,
                                List.of()
                        )
                );

                continue;
            }

            // Count replicas confirmed by their storage nodes.
            int successfulReplicas = (int) chunkReplicas.stream()
                    .filter(replica ->
                            replica.getStatus() == ChunkReplicaStatus.AVAILABLE
                    )
                    .count();

            // Count replicas whose storage attempts are still pending.
            long pendingReplicas = chunkReplicas.stream()
                    .filter(replica ->
                            replica.getStatus() == ChunkReplicaStatus.PENDING
                    )
                    .count();

            // Determine the overall distribution state of this chunk.
            ChunkDistributionState distributionState;

            if (successfulReplicas >= requiredReplicas) {

                distributionState = ChunkDistributionState.DISTRIBUTED;

                distributedParts++;

            } else if (pendingReplicas > 0) {

                distributionState = ChunkDistributionState.DISTRIBUTING;

            } else if (chunkReplicas.stream().anyMatch(
                    replica ->
                            replica.getStatus() == ChunkReplicaStatus.FAILED
            )) {

                distributionState = ChunkDistributionState.RETRY_REQUIRED;

            } else {

                distributionState =
                        ChunkDistributionState.WAITING_FOR_DISTRIBUTION;
            }

            // Convert database replica entities into API response objects.
            List<ReplicaProgressResponse> replicaResponses =
                    chunkReplicas.stream()
                            .map(replica ->
                                    new ReplicaProgressResponse(
                                            replica.getId().getNodeId(),
                                            replica.getStatus()
                                    )
                            )
                            .toList();
            // Prefer the original upload-part metadata when available.
            // After cleanup, use the persisted logical chunk metadata.
            long partSizeBytes = uploadedPart != null
                    ? uploadedPart.getSizeBytes()
                    : completedChunk.getSizeBytes();

            chunkProgress.add(
                    new ChunkProgressResponse(
                            partNumber,
                            true,
                            partSizeBytes,
                            successfulReplicas,
                            requiredReplicas,
                            distributionState,
                            replicaResponses
                    )
            );
        }

        // Return the complete status snapshot.
        return new UploadStatusResponse(
                session.getId(),
                objectId,
                session.getStatus(),
                object.getSizeBytes(),
                receivedBytes,
                totalParts,
                receivedParts,
                distributedParts,
                requiredReplicas,
                chunkProgress
        );
    }
}
