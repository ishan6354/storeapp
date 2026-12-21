package com.stranger.application.repository;

import com.stranger.application.domain.ChunkReplicaStatus;
import com.stranger.application.domain.ObjectChunkReplica;
import com.stranger.application.domain.ObjectChunkReplicaId;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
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

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT r
        FROM ObjectChunkReplica r
        WHERE r.id.objectId = :objectId
          AND r.id.chunkNumber = :chunkNumber
          AND r.id.nodeId = :nodeId
        """)
    Optional<ObjectChunkReplica> findForRepairUpdate(
            @Param("objectId") UUID objectId,
            @Param("chunkNumber") int chunkNumber,
            @Param("nodeId") String nodeId
    );

    // Find repair claims whose ownership periods have expired.
// The limit prevents retrieving too many records at once.
    List<ObjectChunkReplica>
    findAllByStatusAndRepairLeaseUntilBeforeOrderByRepairLeaseUntilAsc(
            ChunkReplicaStatus status,
            Instant repairLeaseUntil,
            Pageable pageable
    );

    @Query(value = """
        SELECT
            r.object_id AS "objectId",
            r.chunk_number AS "chunkNumber",
            r.node_id AS "nodeId",
            c.size_bytes AS "expectedSizeBytes",
            c.checksum_sha256 AS "expectedChecksumSha256"

        FROM object_chunk_replicas r

        JOIN object_chunks c
            ON c.object_id = r.object_id
            AND c.chunk_number = r.chunk_number

        WHERE r.status = 'AVAILABLE'
          AND r.node_id IN (:healthyNodeIds)

          -- Ignore replicas currently owned by another verification process.
          -- Expired leases remain eligible for a new verification attempt.
          AND (
              r.verification_lease_until IS NULL
              OR r.verification_lease_until <= CURRENT_TIMESTAMP
          )

        ORDER BY
            r.last_verification_attempt_at ASC NULLS FIRST,
            r.updated_at ASC,
            r.object_id,
            r.chunk_number,
            r.node_id

        LIMIT :batchSize
        """, nativeQuery = true)
    List<ReplicaVerificationProjection> findNextReplicasForVerification(
            @Param("healthyNodeIds") List<String> healthyNodeIds,
            @Param("batchSize") int batchSize
    );

    @Query(value = """
        SELECT
            object_id AS "objectId",
            chunk_number AS "chunkNumber",
            node_id AS "nodeId"

        FROM object_chunk_replicas

        WHERE status = 'CORRUPT'
          AND node_id IN (:healthyNodeIds)

          -- Skip replicas currently owned by another cleanup operation.
          -- Expired leases are eligible for another attempt.
          AND (
              cleanup_lease_until IS NULL
              OR cleanup_lease_until <= CURRENT_TIMESTAMP
          )

        ORDER BY
            updated_at ASC,
            object_id,
            chunk_number,
            node_id

        LIMIT :batchSize
        """, nativeQuery = true)
    List<CorruptReplicaProjection> findCorruptReplicasForCleanup(
            @Param("healthyNodeIds") List<String> healthyNodeIds,
            @Param("batchSize") int batchSize
    );

    @Query(value = """
        SELECT EXISTS (
            SELECT 1
            FROM object_chunk_replicas
            WHERE object_id = :objectId

              -- An active replica repair must finish first.
              AND (
                  (
                      repair_lease_until IS NOT NULL
                      AND repair_lease_until > CURRENT_TIMESTAMP
                  )

                  -- An active verification must finish first.
                  OR (
                      verification_lease_until IS NOT NULL
                      AND verification_lease_until > CURRENT_TIMESTAMP
                  )

                  -- An active corrupt-file cleanup must finish first.
                  OR (
                      cleanup_lease_until IS NOT NULL
                      AND cleanup_lease_until > CURRENT_TIMESTAMP
                  )
              )
        )
        """, nativeQuery = true)
    boolean existsActiveReplicaOperationsForObject(
            @Param("objectId") UUID objectId
    );

    @Query(value = """
        SELECT
            r.object_id AS "objectId",
            r.chunk_number AS "chunkNumber"
        FROM object_chunk_replicas r
        JOIN objects o
            ON o.id = r.object_id
        WHERE o.status = 'ACTIVE'
          AND o.storage_mode = 'DISTRIBUTED'
          AND r.status = 'AVAILABLE'
          AND r.node_id IN (:healthyNodeIds)
        GROUP BY r.object_id, r.chunk_number
        HAVING COUNT(DISTINCT r.node_id) > :replicationFactor
        ORDER BY r.object_id, r.chunk_number
        LIMIT :batchSize
        """, nativeQuery = true)
    List<OverReplicatedChunkProjection> findOverReplicatedChunksOnHealthyNodes(
            @Param("healthyNodeIds") Collection<String> healthyNodeIds,
            @Param("replicationFactor") int replicationFactor,
            @Param("batchSize") int batchSize
    );



}
