package com.stranger.application.repository;

import com.stranger.application.domain.ChunkReplicaStatus;
import com.stranger.application.domain.ObjectChunkReplica;
import com.stranger.application.domain.ObjectChunkReplicaId;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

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

    /**
     * Finds abandoned PENDING replicas that can safely be recovered.
     *
     * There are two eligible cases:
     *
     * 1. A repair lease has expired.
     * 2. A replica has no repair lease, but its parent object is already
     *    ACTIVE and DISTRIBUTED.
     *
     * The second case handles replicas left behind when a coordinator
     * crashes during upload completion and a subsequent retry uses
     * different storage nodes.
     *
     * We deliberately exclude objects that are still UPLOADING.
     * Their initial replica-storage operations may still be running.
     *
     * Results are bounded and ordered deterministically.
     */
    @Query(value = """
    SELECT r.*
    FROM object_chunk_replicas r

    JOIN objects o
        ON o.id = r.object_id

    WHERE r.status = 'PENDING'

      AND o.status = 'ACTIVE'
      AND o.storage_mode = 'DISTRIBUTED'

      AND (
          r.repair_lease_until IS NULL
          OR r.repair_lease_until <= :now
      )

    ORDER BY
        COALESCE(r.repair_lease_until, r.updated_at) ASC,
        r.object_id ASC,
        r.chunk_number ASC,
        r.node_id ASC

    LIMIT :batchSize
    """, nativeQuery = true)
    List<ObjectChunkReplica> findAbandonedPendingReplicas(
            @Param("now") Instant now,
            @Param("batchSize") int batchSize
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

    /*
     * Finds healthy AVAILABLE replicas that can serve as recovery
     * copies while a corrupted replica is being cleaned.
     *
     * The corrupt node is excluded explicitly.
     * Expected size and checksum come from logical chunk metadata.
     */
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

        JOIN objects o
            ON o.id = r.object_id

        WHERE r.object_id = :objectId
          AND r.chunk_number = :chunkNumber
          AND r.status = 'AVAILABLE'
          AND r.node_id <> :excludedNodeId
          AND r.node_id IN (:healthyNodeIds)
          AND o.status = 'ACTIVE'
          AND o.storage_mode = 'DISTRIBUTED'

        ORDER BY
            r.last_verified_at DESC NULLS LAST,
            r.updated_at ASC,
            r.node_id ASC
        """, nativeQuery = true)
    List<ReplicaVerificationProjection> findAvailableReplicasForCorruptCleanup(
            @Param("objectId") UUID objectId,
            @Param("chunkNumber") int chunkNumber,
            @Param("excludedNodeId") String excludedNodeId,
            @Param("healthyNodeIds") List<String> healthyNodeIds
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

    JOIN object_chunks c
        ON c.object_id = r.object_id
        AND c.chunk_number = r.chunk_number

    WHERE o.status = 'ACTIVE'
      AND o.storage_mode = 'DISTRIBUTED'
      AND r.status = 'AVAILABLE'
      AND r.node_id IN (:healthyNodeIds)

    GROUP BY
        r.object_id,
        r.chunk_number,
        c.last_excess_replica_cleanup_checked_at,
        c.created_at

    HAVING COUNT(DISTINCT r.node_id) > :replicationFactor

    ORDER BY
        c.last_excess_replica_cleanup_checked_at ASC NULLS FIRST,
        c.created_at ASC,
        r.object_id ASC,
        r.chunk_number ASC

    LIMIT :batchSize
    """, nativeQuery = true)
    List<OverReplicatedChunkProjection> findOverReplicatedChunksOnHealthyNodes(
            @Param("healthyNodeIds") Collection<String> healthyNodeIds,
            @Param("replicationFactor") int replicationFactor,
            @Param("batchSize") int batchSize
    );
    /**
     * Records that excess-replica cleanup examined a logical chunk.
     *
     * PostgreSQL stores this scheduling history so all coordinators
     * observe the same cleanup ordering.
     */
    @Transactional
    @Modifying(
            clearAutomatically = true,
            flushAutomatically = true
    )
    @Query(value = """
    UPDATE object_chunks
    SET last_excess_replica_cleanup_checked_at = CURRENT_TIMESTAMP
    WHERE object_id = :objectId
      AND chunk_number = :chunkNumber
    """, nativeQuery = true)
    int markExcessReplicaCleanupChecked(
            @Param("objectId") UUID objectId,
            @Param("chunkNumber") int chunkNumber
    );



}
