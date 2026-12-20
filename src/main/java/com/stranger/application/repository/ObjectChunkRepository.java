package com.stranger.application.repository;



import com.stranger.application.domain.ObjectChunk;
import com.stranger.application.domain.ObjectChunkId;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ObjectChunkRepository
        extends JpaRepository<ObjectChunk, ObjectChunkId> {

    // Retrieve all logical chunks belonging to an object in order.
    List<ObjectChunk> findAllById_ObjectIdOrderById_ChunkNumberAsc(
            UUID objectId
    );


    @Query(value = """
        SELECT
            c.object_id AS "objectId",
            c.chunk_number AS "chunkNumber",
            c.size_bytes AS "sizeBytes",
            c.checksum_sha256 AS "checksumSha256",
            COUNT(r.node_id) AS "availableReplicas"

        FROM object_chunks c

        JOIN objects o
            ON o.id = c.object_id

        LEFT JOIN object_chunk_replicas r
            ON r.object_id = c.object_id
            AND r.chunk_number = c.chunk_number
            AND r.status = 'AVAILABLE'

        WHERE o.status = 'ACTIVE'
            AND o.storage_mode = 'DISTRIBUTED'

        GROUP BY
            c.object_id,
            c.chunk_number,
            c.size_bytes,
            c.checksum_sha256,
            c.created_at

        HAVING COUNT(r.node_id) < :requiredReplicas

        ORDER BY c.created_at ASC

        LIMIT :batchSize
        """, nativeQuery = true)
    List<UnderReplicatedChunkProjection> findUnderReplicatedChunks(
            @Param("requiredReplicas") int requiredReplicas,
            @Param("batchSize") int batchSize
    );

    // Acquire an exclusive lock on a logical chunk during repair preparation.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT c
        FROM ObjectChunk c
        WHERE c.id.objectId = :objectId
          AND c.id.chunkNumber = :chunkNumber
        """)
    Optional<ObjectChunk> findForRepair(
            @Param("objectId") UUID objectId,
            @Param("chunkNumber") int chunkNumber
    );

    @Query(value = """
        SELECT
            c.object_id AS "objectId",
            c.chunk_number AS "chunkNumber",
            c.size_bytes AS "sizeBytes",
            c.checksum_sha256 AS "checksumSha256",
            COUNT(r.node_id) AS "availableReplicas"

        FROM object_chunks c

        JOIN objects o
            ON o.id = c.object_id

        LEFT JOIN object_chunk_replicas r
            ON r.object_id = c.object_id
            AND r.chunk_number = c.chunk_number
            AND r.status = 'AVAILABLE'
            AND r.node_id IN (:healthyNodeIds)

        WHERE o.status = 'ACTIVE'
            AND o.storage_mode = 'DISTRIBUTED'

        GROUP BY
            c.object_id,
            c.chunk_number,
            c.size_bytes,
            c.checksum_sha256,
            c.created_at

        HAVING COUNT(r.node_id) < :requiredReplicas

        ORDER BY c.created_at ASC

        LIMIT :batchSize
        """, nativeQuery = true)
    List<UnderReplicatedChunkProjection> findUnderReplicatedChunksOnHealthyNodes(
            @Param("requiredReplicas") int requiredReplicas,
            @Param("batchSize") int batchSize,
            @Param("healthyNodeIds") List<String> healthyNodeIds
    );

    List<ObjectChunk> findAllById_ObjectIdOrderById_ChunkNumber(
            UUID objectId
    );
}