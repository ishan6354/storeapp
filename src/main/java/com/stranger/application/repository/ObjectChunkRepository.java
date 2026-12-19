package com.stranger.application.repository;



import com.stranger.application.domain.ObjectChunk;
import com.stranger.application.domain.ObjectChunkId;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface ObjectChunkRepository
        extends JpaRepository<ObjectChunk, ObjectChunkId> {

    // Retrieve all logical chunks belonging to an object in order.
    List<ObjectChunk> findAllById_ObjectIdOrderById_ChunkNumberAsc(
            UUID objectId
    );
}