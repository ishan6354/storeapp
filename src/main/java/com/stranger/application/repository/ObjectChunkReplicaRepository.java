package com.stranger.application.repository;

import com.stranger.application.domain.ChunkReplicaStatus;
import com.stranger.application.domain.ObjectChunkReplica;
import com.stranger.application.domain.ObjectChunkReplicaId;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface ObjectChunkReplicaRepository
        extends JpaRepository<ObjectChunkReplica, ObjectChunkReplicaId> {

    // Find all physical copies of a particular chunk.
    List<ObjectChunkReplica> findAllById_ObjectIdAndId_ChunkNumber(
            UUID objectId,
            int chunkNumber
    );

    // Find all replicas belonging to an object.
    List<ObjectChunkReplica> findAllById_ObjectId(UUID objectId);

    // Find replicas on a particular node with a given status.
    List<ObjectChunkReplica> findAllById_NodeIdAndStatus(
            String nodeId,
            ChunkReplicaStatus status
    );
}
