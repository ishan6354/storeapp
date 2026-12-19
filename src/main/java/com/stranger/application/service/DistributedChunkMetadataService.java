package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.ObjectChunk;
import com.stranger.application.domain.ObjectChunkId;
import com.stranger.application.domain.ObjectChunkReplica;
import com.stranger.application.domain.ObjectChunkReplicaId;
import com.stranger.application.exception.ObjectIntegrityException;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.ObjectChunkRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
public class DistributedChunkMetadataService {

    private final ObjectChunkRepository chunkRepository;
    private final ObjectChunkReplicaRepository replicaRepository;

    public DistributedChunkMetadataService(
            ObjectChunkRepository chunkRepository,
            ObjectChunkReplicaRepository replicaRepository
    ) {
        this.chunkRepository = chunkRepository;
        this.replicaRepository = replicaRepository;
    }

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

            // Mark the replica as pending before attempting storage.
            replica.markPending();

            replicaRepository.save(replica);
        }

        // Flush all replica records before completing this transaction.
        replicaRepository.flush();
    }

    @Transactional
    public void markReplicaAvailable(
            UUID objectId,
            int chunkNumber,
            String nodeId
    ) {

        ObjectChunkReplicaId replicaId = new ObjectChunkReplicaId(
                objectId,
                chunkNumber,
                nodeId
        );

        // Retrieve the replica record that was created during preparation.
        ObjectChunkReplica replica = replicaRepository.findById(replicaId)
                .orElseThrow(() -> new IllegalStateException(
                        "Replica metadata was not found."
                ));

        // The storage node confirmed successful storage.
        replica.markAvailable();

        replicaRepository.save(replica);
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
}
