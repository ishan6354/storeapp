package com.stranger.application.repository;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

// Contains only the information required to verify one replica.
public interface ReplicaVerificationProjection {

    UUID getObjectId();

    Integer getChunkNumber();

    String getNodeId();

    Long getExpectedSizeBytes();

    String getExpectedChecksumSha256();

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
}