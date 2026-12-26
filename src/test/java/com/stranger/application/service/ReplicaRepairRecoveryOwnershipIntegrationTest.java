package com.stranger.application.service;

import com.stranger.application.domain.ChunkReplicaStatus;
import com.stranger.application.exception.ObjectStateConflictException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
@Import(DistributedChunkMetadataService.class)
class ReplicaRepairRecoveryOwnershipIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");

    private static final String NODE_1 = "storage-node-1";
    private static final String NODE_2 = "storage-node-2";
    private static final String NODE_3 = "storage-node-3";

    private static final int CHUNK_NUMBER = 1;
    private static final int REPLICATION_FACTOR = 2;

    private static final String CHECKSUM = "a".repeat(64);

    private static final Set<String> HEALTHY_NODES =
            Set.of(NODE_1, NODE_2, NODE_3);

    @Autowired
    private DistributedChunkMetadataService metadataService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {

        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        registry.add(
                "spring.datasource.driver-class-name",
                POSTGRES::getDriverClassName
        );

        registry.add("spring.liquibase.enabled", () -> true);

        registry.add(
                "spring.liquibase.change-log",
                () -> "classpath:/db/changelog/db.changelog-master.yaml"
        );

        registry.add(
                "storeapp.replication-factor",
                () -> REPLICATION_FACTOR
        );
    }

    // =========================================================
    // TEST 1: RECOVER, RECLAIM AND FENCE THE OLD OWNER
    // =========================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldAllowNewRepairOwnerAfterExpiredRepairRecovery() {

        UUID objectId = createObjectAndChunk("ACTIVE", "DISTRIBUTED");

        UUID oldToken = UUID.randomUUID();

        // One existing healthy replica.
        insertReplica(objectId, NODE_1, "AVAILABLE", null, null);

        // A second replica was abandoned by a crashed coordinator.
        insertReplica(
                objectId,
                NODE_2,
                "PENDING",
                Instant.now().minus(Duration.ofMinutes(10)),
                oldToken
        );

        // 1. Recover the abandoned operation.
        int recovered = metadataService.recoverExpiredRepairClaims(50);

        assertEquals(1, recovered);

        ReplicaState recoveredState = findReplica(objectId, NODE_2);

        assertEquals("FAILED", recoveredState.status());
        assertNull(recoveredState.repairLeaseToken());
        assertNull(recoveredState.repairLeaseUntil());

        // 2. A new coordinator claims the failed replica.
        Optional<UUID> newTokenResult =
                metadataService.claimReplicaRepair(
                        objectId,
                        CHUNK_NUMBER,
                        NODE_2,
                        HEALTHY_NODES,
                        REPLICATION_FACTOR,
                        Instant.now().plus(Duration.ofMinutes(10))
                );

        assertTrue(newTokenResult.isPresent());

        UUID newToken = newTokenResult.orElseThrow();

        assertNotEquals(oldToken, newToken);

        ReplicaState newOwnerState = findReplica(objectId, NODE_2);

        assertEquals("PENDING", newOwnerState.status());
        assertEquals(newToken, newOwnerState.repairLeaseToken());
        assertTrue(
                newOwnerState.repairLeaseUntil()
                        .toInstant()
                        .isAfter(Instant.now())
        );

        // 3. The old coordinator attempts to mark the repair failed.
        // This must be a no-op, not an exception.
        metadataService.markRepairReplicaFailed(
                objectId,
                CHUNK_NUMBER,
                NODE_2,
                oldToken
        );

        ReplicaState afterOldFailure = findReplica(objectId, NODE_2);

        assertEquals("PENDING", afterOldFailure.status());
        assertEquals(newToken, afterOldFailure.repairLeaseToken());

        // 4. The old coordinator attempts to finalize successfully.
        assertThrows(
                ObjectStateConflictException.class,
                () -> metadataService.markRepairReplicaAvailable(
                        objectId,
                        CHUNK_NUMBER,
                        NODE_2,
                        oldToken
                )
        );

        ReplicaState afterStaleFinalization =
                findReplica(objectId, NODE_2);

        assertEquals("PENDING", afterStaleFinalization.status());
        assertEquals(newToken, afterStaleFinalization.repairLeaseToken());

        // 5. The current owner can finalize successfully.
        metadataService.markRepairReplicaAvailable(
                objectId,
                CHUNK_NUMBER,
                NODE_2,
                newToken
        );

        ReplicaState completedState = findReplica(objectId, NODE_2);

        assertEquals("AVAILABLE", completedState.status());
        assertNull(completedState.repairLeaseToken());
        assertNull(completedState.repairLeaseUntil());
    }

    // =========================================================
    // TEST 2: RECOVER A NULL-LEASE PENDING REPLICA
    // =========================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldRecoverPendingReplicaWithNullLeaseForActiveDistributedObject() {

        UUID objectId = createObjectAndChunk("ACTIVE", "DISTRIBUTED");

        insertReplica(objectId, NODE_1, "AVAILABLE", null, null);

        // Abandoned initial replica record with no repair lease.
        insertReplica(objectId, NODE_2, "PENDING", null, null);

        int recovered = metadataService.recoverExpiredRepairClaims(50);

        assertEquals(1, recovered);

        ReplicaState state = findReplica(objectId, NODE_2);

        assertEquals("FAILED", state.status());
        assertNull(state.repairLeaseToken());
        assertNull(state.repairLeaseUntil());
    }

    // =========================================================
    // TEST 3: PROTECT AN UPLOADING OBJECT
    // =========================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldNotRecoverPendingReplicaWhileParentObjectIsUploading() {

        UUID objectId = createObjectAndChunk(
                "UPLOADING",
                "DISTRIBUTED"
        );

        UUID leaseToken = UUID.randomUUID();

        insertReplica(
                objectId,
                NODE_1,
                "PENDING",
                Instant.now().minus(Duration.ofMinutes(10)),
                leaseToken
        );

        int recovered = metadataService.recoverExpiredRepairClaims(50);

        assertEquals(0, recovered);

        ReplicaState state = findReplica(objectId, NODE_1);

        assertEquals("PENDING", state.status());
        assertEquals(leaseToken, state.repairLeaseToken());
    }

    // =========================================================
    // DATABASE FIXTURE: OBJECT AND CHUNK
    // =========================================================

    private UUID createObjectAndChunk(
            String status,
            String storageMode
    ) {

        UUID objectId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO objects (
                    id,
                    original_filename,
                    size_bytes,
                    status,
                    created_at,
                    updated_at,
                    storage_mode
                )
                VALUES (
                    ?, ?, ?, ?,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP,
                    ?
                )
                """,
                objectId,
                "repair-recovery-ownership-test.txt",
                100L,
                status,
                storageMode
        );

        jdbcTemplate.update(
                """
                INSERT INTO object_chunks (
                    object_id,
                    chunk_number,
                    size_bytes,
                    checksum_sha256,
                    created_at
                )
                VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP)
                """,
                objectId,
                CHUNK_NUMBER,
                100L,
                CHECKSUM
        );

        return objectId;
    }

    // =========================================================
    // DATABASE FIXTURE: REPLICA
    // =========================================================

    private void insertReplica(
            UUID objectId,
            String nodeId,
            String status,
            Instant leaseUntil,
            UUID leaseToken
    ) {

        Timestamp leaseTimestamp = leaseUntil == null
                ? null
                : Timestamp.from(leaseUntil);

        jdbcTemplate.update(
                """
                INSERT INTO object_chunk_replicas (
                    object_id,
                    chunk_number,
                    node_id,
                    status,
                    created_at,
                    updated_at,
                    repair_lease_until,
                    repair_lease_token
                )
                VALUES (
                    ?, ?, ?, ?,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP,
                    ?, ?
                )
                """,
                objectId,
                CHUNK_NUMBER,
                nodeId,
                status,
                leaseTimestamp,
                leaseToken
        );
    }

    // =========================================================
    // DATABASE STATE VERIFICATION
    // =========================================================

    private ReplicaState findReplica(
            UUID objectId,
            String nodeId
    ) {

        return jdbcTemplate.queryForObject(
                """
                SELECT
                    status,
                    repair_lease_token,
                    repair_lease_until
                FROM object_chunk_replicas
                WHERE object_id = ?
                  AND chunk_number = ?
                  AND node_id = ?
                """,
                (resultSet, rowNumber) -> new ReplicaState(
                        resultSet.getString("status"),
                        resultSet.getObject(
                                "repair_lease_token",
                                UUID.class
                        ),
                        resultSet.getTimestamp("repair_lease_until")
                ),
                objectId,
                CHUNK_NUMBER,
                nodeId
        );
    }

    private record ReplicaState(
            String status,
            UUID repairLeaseToken,
            Timestamp repairLeaseUntil
    ) {
    }
}