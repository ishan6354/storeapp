package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.*;
import com.stranger.application.exception.ObjectIntegrityException;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.ObjectChunkRepository;
import com.stranger.application.websocket.dto.UploadProgressEventType;
import com.stranger.application.websocket.event.UploadProgressApplicationEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class DistributedChunkMetadataService {

    private final ObjectChunkRepository chunkRepository;
    private final ObjectChunkReplicaRepository replicaRepository;
    private final ApplicationEventPublisher applicationEventPublisher;
    private final StorageNodeProperties nodeProperties;

    @Transactional
    public void prepareChunk(
            UUID objectId,
            int chunkNumber,
            long sizeBytes,
            String checksumSha256,
            List<StorageNodeProperties.Node> selectedNodes
    ) {

        // Identify the logical chunk using its composite primary key.
        ObjectChunkId chunkId = new ObjectChunkId(
                objectId,
                chunkNumber
        );

        // Check whether this logical chunk was already recorded.
        ObjectChunk chunk = chunkRepository.findById(chunkId)
                .orElse(null);

        if (chunk == null) {

            // Create the logical chunk record before creating its replicas.
            chunk = new ObjectChunk(
                    objectId,
                    chunkNumber,
                    sizeBytes,
                    checksumSha256
            );

            chunkRepository.saveAndFlush(chunk);

        } else {

            // An existing logical chunk must always represent identical data.
            if (chunk.getSizeBytes() != sizeBytes
                    || !chunk.getChecksumSha256().equals(checksumSha256)) {

                throw new ObjectIntegrityException(
                        objectId,
                        "Chunk metadata conflicts with an existing chunk."
                );
            }
        }

        // Prepare a replica record for every selected storage node.
        for (StorageNodeProperties.Node node : selectedNodes) {

            ObjectChunkReplicaId replicaId = new ObjectChunkReplicaId(
                    objectId,
                    chunkNumber,
                    node.id()
            );

            ObjectChunkReplica replica = replicaRepository
                    .findById(replicaId)
                    .orElseGet(() -> new ObjectChunkReplica(
                            objectId,
                            chunkNumber,
                            node.id()
                    ));

            // Only new or previously failed replicas need a new storage attempt.
            if (replica.getStatus() != ChunkReplicaStatus.AVAILABLE) {
                replica.markPending();
            }

            replicaRepository.save(replica);
        }

        // Flush all replica records before completing this transaction.
        replicaRepository.flush();
    }

    @Transactional
    public void markReplicaAvailable(
            UUID uploadId,
            UUID objectId,
            int chunkNumber,
            String nodeId
    ) {

        // Identify the physical replica using its composite primary key.
        ObjectChunkReplicaId replicaId = new ObjectChunkReplicaId(
                objectId,
                chunkNumber,
                nodeId
        );

        // Retrieve the replica record created during preparation.
        ObjectChunkReplica replica = replicaRepository.findById(replicaId)
                .orElseThrow(() -> new IllegalStateException(
                        "Replica metadata was not found."
                ));

        // Avoid publishing duplicate events for an already available replica.
        boolean newlyAvailable =
                replica.getStatus() != ChunkReplicaStatus.AVAILABLE;

        // Count available replicas before changing this replica's status.
        long availableBefore = replicaRepository
                .findAllById_ObjectIdAndId_ChunkNumber(objectId, chunkNumber)
                .stream()
                .filter(existing ->
                        existing.getStatus() == ChunkReplicaStatus.AVAILABLE
                )
                .count();

        // Mark this physical copy as successfully stored.
        replica.markAvailable();

        // Persist the status change before calculating the new replica count.
        replicaRepository.saveAndFlush(replica);

        // Retrieve the updated number of available replicas.
        long availableAfter = replicaRepository
                .findAllById_ObjectIdAndId_ChunkNumber(objectId, chunkNumber)
                .stream()
                .filter(existing ->
                        existing.getStatus() == ChunkReplicaStatus.AVAILABLE
                )
                .count();

        int successfulReplicas = Math.toIntExact(availableAfter);

        int requiredReplicas = nodeProperties.replicationFactor();

        // Publish only when a replica has newly become available.
        if (newlyAvailable) {

            applicationEventPublisher.publishEvent(
                    new UploadProgressApplicationEvent(
                            uploadId,
                            UploadProgressEventType.REPLICA_STORED,
                            chunkNumber,
                            null,
                            null,
                            successfulReplicas,
                            requiredReplicas,
                            "Chunk replica stored on " + nodeId
                    )
            );
        }

        // Detect the transition from insufficient replicas to the
        // required replication factor.
        if (availableBefore < requiredReplicas
                && availableAfter >= requiredReplicas) {

            applicationEventPublisher.publishEvent(
                    new UploadProgressApplicationEvent(
                            uploadId,
                            UploadProgressEventType.CHUNK_DISTRIBUTED,
                            chunkNumber,
                            null,
                            null,
                            successfulReplicas,
                            requiredReplicas,
                            "Chunk successfully distributed across storage nodes."
                    )
            );
        }
    }

    @Transactional
    public void markReplicaFailed(
            UUID objectId,
            int chunkNumber,
            String nodeId
    ) {

        ObjectChunkReplicaId replicaId = new ObjectChunkReplicaId(
                objectId,
                chunkNumber,
                nodeId
        );

        ObjectChunkReplica replica = replicaRepository.findById(replicaId)
                .orElseThrow(() -> new IllegalStateException(
                        "Replica metadata was not found."
                ));

        // Record that this storage attempt did not complete successfully.
        replica.markFailed();

        replicaRepository.save(replica);
    }

    @Transactional
    public boolean claimReplicaRepair(
            UUID objectId,
            int chunkNumber,
            String targetNodeId,
            int requiredReplicas
    ) {

        // Lock the logical chunk to prevent concurrent repair claims.
        chunkRepository.findForRepair(objectId, chunkNumber)
                .orElseThrow(() -> new IllegalStateException(
                        "Logical chunk was not found."
                ));

        // Retrieve all currently recorded physical copies.
        List<ObjectChunkReplica> replicas =
                replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                        objectId,
                        chunkNumber
                );

        // Count the copies confirmed as available.
        long availableReplicas = replicas.stream()
                .filter(replica ->
                        replica.getStatus() == ChunkReplicaStatus.AVAILABLE
                )
                .count();

        // Another operation may already have restored the required copies.
        if (availableReplicas >= requiredReplicas) {
            return false;
        }

        // Only one repair operation should be active for a chunk.
        boolean repairInProgress = replicas.stream()
                .anyMatch(replica ->
                        replica.getStatus() == ChunkReplicaStatus.PENDING
                );

        if (repairInProgress) {
            return false;
        }

        // Identify the replica record for our selected destination.
        ObjectChunkReplicaId replicaId = new ObjectChunkReplicaId(
                objectId,
                chunkNumber,
                targetNodeId
        );

        ObjectChunkReplica replica = replicaRepository.findById(replicaId)
                .orElseGet(() -> new ObjectChunkReplica(
                        objectId,
                        chunkNumber,
                        targetNodeId
                ));

        // Do not overwrite an already available copy.
        if (replica.getStatus() == ChunkReplicaStatus.AVAILABLE) {
            return false;
        }

        // Mark the destination as undergoing a repair operation.
        replica.markPending();

        replicaRepository.saveAndFlush(replica);

        return true;
    }

    @Transactional
    public void markRepairReplicaAvailable(
            UUID objectId,
            int chunkNumber,
            String nodeId
    ) {

        // Identify the destination replica.
        ObjectChunkReplicaId replicaId = new ObjectChunkReplicaId(
                objectId,
                chunkNumber,
                nodeId
        );

        ObjectChunkReplica replica = replicaRepository.findById(replicaId)
                .orElseThrow(() -> new IllegalStateException(
                        "Repair replica metadata was not found."
                ));

        // The destination successfully stored and verified the chunk.
        replica.markAvailable();

        replicaRepository.saveAndFlush(replica);
    }
}
