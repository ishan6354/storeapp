package com.stranger.application.repository;

import org.junit.jupiter.api.Test;
import com.stranger.application.domain.ObjectChunkReplica;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
class ObjectChunkReplicaRepositoryIntegrationTest {

    // Use a real PostgreSQL instance in an isolated Docker container.
    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");

    // Provide the container's connection details to Spring Boot.
    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {

        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name",
                POSTGRES::getDriverClassName);

        // Use the project's actual Liquibase migrations.
        registry.add("spring.liquibase.enabled", () -> true);
        registry.add(
                "spring.liquibase.change-log",
                () -> "classpath:/db/changelog/db.changelog-master.yaml"
        );
    }

    @Autowired
    private ObjectChunkReplicaRepository replicaRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private static final String NODE_1 = "storage-node-1";
    private static final String NODE_2 = "storage-node-2";
    private static final String NODE_3 = "storage-node-3";
    private static final String NODE_4 = "storage-node-4";

    private static final int REPLICATION_FACTOR = 2;

    private static final String CHECKSUM =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    // =========================================================
    // TEST 1: Detect an actually over-replicated chunk.
    // =========================================================

    @Test
    void shouldFindChunkWithMoreHealthyAvailableReplicasThanRequired() {

        UUID objectId = newObjectId(1);

        insertObject(objectId, "ACTIVE", "DISTRIBUTED");
        insertChunk(objectId, 1);

        insertReplica(objectId, 1, NODE_1, "AVAILABLE");
        insertReplica(objectId, 1, NODE_2, "AVAILABLE");
        insertReplica(objectId, 1, NODE_3, "AVAILABLE");

        List<OverReplicatedChunkProjection> results =
                replicaRepository.findOverReplicatedChunksOnHealthyNodes(
                        Set.of(NODE_1, NODE_2, NODE_3),
                        REPLICATION_FACTOR,
                        50
                );

        assertEquals(1, results.size());
        assertEquals(objectId, results.get(0).getObjectId());
        assertEquals(1, results.get(0).getChunkNumber());
    }

    // =========================================================
    // TEST 2: Exactly the required number must not be selected.
    // =========================================================

    @Test
    void shouldNotFindChunkWhenReplicaCountEqualsReplicationFactor() {

        UUID objectId = newObjectId(2);

        insertObject(objectId, "ACTIVE", "DISTRIBUTED");
        insertChunk(objectId, 1);

        insertReplica(objectId, 1, NODE_1, "AVAILABLE");
        insertReplica(objectId, 1, NODE_2, "AVAILABLE");

        List<OverReplicatedChunkProjection> results =
                replicaRepository.findOverReplicatedChunksOnHealthyNodes(
                        Set.of(NODE_1, NODE_2, NODE_3),
                        REPLICATION_FACTOR,
                        50
                );

        assertTrue(results.isEmpty());
    }

    // =========================================================
    // TEST 3: Unhealthy nodes must not contribute to the count.
    // =========================================================

    @Test
    void shouldIgnoreReplicasOnUnhealthyNodes() {

        UUID objectId = newObjectId(3);

        insertObject(objectId, "ACTIVE", "DISTRIBUTED");
        insertChunk(objectId, 1);

        insertReplica(objectId, 1, NODE_1, "AVAILABLE");
        insertReplica(objectId, 1, NODE_2, "AVAILABLE");
        insertReplica(objectId, 1, NODE_4, "AVAILABLE");

        List<OverReplicatedChunkProjection> results =
                replicaRepository.findOverReplicatedChunksOnHealthyNodes(
                        Set.of(NODE_1, NODE_2),
                        REPLICATION_FACTOR,
                        50
                );

        assertTrue(results.isEmpty());
    }

    // =========================================================
    // TEST 4: FAILED and MISSING replicas must not be counted.
    // =========================================================

    @Test
    void shouldIgnoreFailedAndMissingReplicas() {

        UUID objectId = newObjectId(4);

        insertObject(objectId, "ACTIVE", "DISTRIBUTED");
        insertChunk(objectId, 1);

        insertReplica(objectId, 1, NODE_1, "AVAILABLE");
        insertReplica(objectId, 1, NODE_2, "AVAILABLE");

        insertReplica(objectId, 1, NODE_3, "FAILED");
        insertReplica(objectId, 1, NODE_4, "MISSING");

        List<OverReplicatedChunkProjection> results =
                replicaRepository.findOverReplicatedChunksOnHealthyNodes(
                        Set.of(NODE_1, NODE_2, NODE_3, NODE_4),
                        REPLICATION_FACTOR,
                        50
                );

        assertTrue(results.isEmpty());
    }

    // =========================================================
    // TEST 5: Only ACTIVE DISTRIBUTED objects are considered.
    // =========================================================

    @Test
    void shouldIgnoreInactiveAndLocalObjects() {

        UUID inactiveObjectId = newObjectId(5);
        UUID localObjectId = newObjectId(6);

        insertObject(inactiveObjectId, "DELETING", "DISTRIBUTED");
        insertChunk(inactiveObjectId, 1);

        insertReplica(inactiveObjectId, 1, NODE_1, "AVAILABLE");
        insertReplica(inactiveObjectId, 1, NODE_2, "AVAILABLE");
        insertReplica(inactiveObjectId, 1, NODE_3, "AVAILABLE");

        insertObject(localObjectId, "ACTIVE", "LOCAL");
        insertChunk(localObjectId, 1);

        insertReplica(localObjectId, 1, NODE_1, "AVAILABLE");
        insertReplica(localObjectId, 1, NODE_2, "AVAILABLE");
        insertReplica(localObjectId, 1, NODE_3, "AVAILABLE");

        List<OverReplicatedChunkProjection> results =
                replicaRepository.findOverReplicatedChunksOnHealthyNodes(
                        Set.of(NODE_1, NODE_2, NODE_3),
                        REPLICATION_FACTOR,
                        50
                );

        assertTrue(results.isEmpty());
    }

    // =========================================================
    // TEST 6: The batch-size limit must be respected.
    // =========================================================

    @Test
    void shouldRespectBatchSizeLimit() {

        UUID objectId = newObjectId(7);

        insertObject(objectId, "ACTIVE", "DISTRIBUTED");

        for (int chunkNumber = 1; chunkNumber <= 2; chunkNumber++) {

            insertChunk(objectId, chunkNumber);

            insertReplica(objectId, chunkNumber, NODE_1, "AVAILABLE");
            insertReplica(objectId, chunkNumber, NODE_2, "AVAILABLE");
            insertReplica(objectId, chunkNumber, NODE_3, "AVAILABLE");
        }

        List<OverReplicatedChunkProjection> results =
                replicaRepository.findOverReplicatedChunksOnHealthyNodes(
                        Set.of(NODE_1, NODE_2, NODE_3),
                        REPLICATION_FACTOR,
                        1
                );

        assertEquals(1, results.size());
        assertEquals(1, results.get(0).getChunkNumber());
    }

    @Test
    void shouldPrioritizeChunksThatHaveNotBeenCheckedForCleanup() {

        UUID objectId = newObjectId(8);

        insertObject(objectId, "ACTIVE", "DISTRIBUTED");

        for (int chunkNumber = 1; chunkNumber <= 2; chunkNumber++) {

            insertChunk(objectId, chunkNumber);

            insertReplica(objectId, chunkNumber, NODE_1, "AVAILABLE");
            insertReplica(objectId, chunkNumber, NODE_2, "AVAILABLE");
            insertReplica(objectId, chunkNumber, NODE_3, "AVAILABLE");
        }

        // First query selects chunk 1.
        List<OverReplicatedChunkProjection> firstBatch =
                replicaRepository.findOverReplicatedChunksOnHealthyNodes(
                        Set.of(NODE_1, NODE_2, NODE_3),
                        REPLICATION_FACTOR,
                        1
                );

        assertEquals(1, firstBatch.size());
        assertEquals(1, firstBatch.get(0).getChunkNumber());

        // Record that chunk 1 was examined.
        assertEquals(
                1,
                replicaRepository.markExcessReplicaCleanupChecked(
                        objectId,
                        1
                )
        );

        // Chunk 2 should now get priority because it has never been checked.
        List<OverReplicatedChunkProjection> secondBatch =
                replicaRepository.findOverReplicatedChunksOnHealthyNodes(
                        Set.of(NODE_1, NODE_2, NODE_3),
                        REPLICATION_FACTOR,
                        1
                );

        assertEquals(1, secondBatch.size());
        assertEquals(2, secondBatch.get(0).getChunkNumber());
    }

    // =========================================================
    // TEST 7: Recover PENDING replica with an expired lease.
    // =========================================================

    @Test
    void shouldFindPendingReplicaWithExpiredRepairLease() {

        UUID objectId = UUID.randomUUID();
        UUID leaseToken = UUID.randomUUID();

        insertObject(objectId, "ACTIVE", "DISTRIBUTED");
        insertChunk(objectId, 1);
        insertReplica(objectId, 1, NODE_1, "PENDING");

        // Simulate a repair operation abandoned two minutes ago.
        setExpiredRepairLease(
                objectId,
                1,
                NODE_1,
                leaseToken
        );

        List<ObjectChunkReplica> candidates =
                findAbandonedPendingReplicas();

        assertEquals(1, candidates.size());

        assertEquals(
                objectId,
                candidates.get(0).getId().getObjectId()
        );

        assertEquals(
                NODE_1,
                candidates.get(0).getId().getNodeId()
        );

        assertEquals(
                leaseToken,
                candidates.get(0).getRepairLeaseToken()
        );

        assertTrue(
                candidates.get(0).getRepairLeaseUntil()
                        .isBefore(Instant.now())
        );
    }

    // =========================================================
    // TEST 8: Recover PENDING replica with a NULL lease.
    // =========================================================

    @Test
    void shouldFindPendingReplicaWithNullLeaseOnActiveDistributedObject() {

        UUID objectId = UUID.randomUUID();

        insertObject(objectId, "ACTIVE", "DISTRIBUTED");
        insertChunk(objectId, 1);

        // An ordinary initial storage attempt has no repair lease.
        insertReplica(objectId, 1, NODE_1, "PENDING");

        List<ObjectChunkReplica> candidates =
                findAbandonedPendingReplicas();

        assertEquals(1, candidates.size());

        ObjectChunkReplica candidate = candidates.get(0);

        assertEquals(
                objectId,
                candidate.getId().getObjectId()
        );

        assertEquals(
                1,
                candidate.getId().getChunkNumber()
        );

        assertEquals(
                NODE_1,
                candidate.getId().getNodeId()
        );

        assertEquals(
                null,
                candidate.getRepairLeaseUntil()
        );

        assertEquals(
                null,
                candidate.getRepairLeaseToken()
        );
    }

    // =========================================================
    // TEST 9: Do not recover NULL-lease replicas during upload.
    // =========================================================

    @Test
    void shouldIgnoreNullLeaseReplicaWhenObjectIsStillUploading() {

        UUID objectId = UUID.randomUUID();

        insertObject(objectId, "UPLOADING", "DISTRIBUTED");
        insertChunk(objectId, 1);
        insertReplica(objectId, 1, NODE_1, "PENDING");

        List<ObjectChunkReplica> candidates =
                findAbandonedPendingReplicas();

        assertTrue(candidates.isEmpty());
    }

    // =========================================================
    // TEST 10: Do not recover a replica with an active lease.
    // =========================================================

    @Test
    void shouldIgnorePendingReplicaWithUnexpiredRepairLease() {

        UUID objectId = UUID.randomUUID();
        UUID leaseToken = UUID.randomUUID();

        insertObject(objectId, "ACTIVE", "DISTRIBUTED");
        insertChunk(objectId, 1);
        insertReplica(objectId, 1, NODE_1, "PENDING");

        // This repair operation is still owned by another coordinator.
        setFutureRepairLease(
                objectId,
                1,
                NODE_1,
                leaseToken
        );

        List<ObjectChunkReplica> candidates =
                findAbandonedPendingReplicas();

        assertTrue(candidates.isEmpty());
    }

    // =========================================================
    // REPLICA RECOVERY QUERY HELPER
    // =========================================================

    /**
     * Executes the actual native PostgreSQL recovery query.
     */
    private List<ObjectChunkReplica> findAbandonedPendingReplicas() {

        return replicaRepository.findAbandonedPendingReplicas(
                Instant.now(),
                50
        );
    }

    /**
     * Assign an expired repair lease to a replica.
     *
     * The interval is evaluated by PostgreSQL itself.
     */
    private void setExpiredRepairLease(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {

        jdbcTemplate.update("""
                UPDATE object_chunk_replicas
                SET repair_lease_until =
                        CURRENT_TIMESTAMP - INTERVAL '2 minutes',
                    repair_lease_token = ?
                WHERE object_id = ?
                  AND chunk_number = ?
                  AND node_id = ?
                """,
                leaseToken,
                objectId,
                chunkNumber,
                nodeId
        );
    }

    /**
     * Assign a repair lease that has not expired.
     */
    private void setFutureRepairLease(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {

        jdbcTemplate.update("""
                UPDATE object_chunk_replicas
                SET repair_lease_until =
                        CURRENT_TIMESTAMP + INTERVAL '10 minutes',
                    repair_lease_token = ?
                WHERE object_id = ?
                  AND chunk_number = ?
                  AND node_id = ?
                """,
                leaseToken,
                objectId,
                chunkNumber,
                nodeId
        );
    }

    // =========================================================
    // DATABASE FIXTURE HELPERS
    // =========================================================

    private UUID newObjectId(int suffix) {

        return UUID.fromString(
                String.format(
                        "00000000-0000-0000-0000-%012d",
                        suffix
                )
        );
    }

    private void insertObject(
            UUID objectId,
            String status,
            String storageMode
    ) {

        jdbcTemplate.update("""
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
                "integration-test.txt",
                100L,
                status,
                storageMode
        );
    }

    private void insertChunk(UUID objectId, int chunkNumber) {

        jdbcTemplate.update("""
                INSERT INTO object_chunks (
                    object_id,
                    chunk_number,
                    size_bytes,
                    checksum_sha256,
                    created_at
                )
                VALUES (
                    ?, ?, ?, ?,
                    CURRENT_TIMESTAMP
                )
                """,
                objectId,
                chunkNumber,
                100L,
                CHECKSUM
        );
    }

    private void insertReplica(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            String status
    ) {

        jdbcTemplate.update("""
                INSERT INTO object_chunk_replicas (
                    object_id,
                    chunk_number,
                    node_id,
                    status,
                    created_at,
                    updated_at
                )
                VALUES (
                    ?, ?, ?, ?,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP
                )
                """,
                objectId,
                chunkNumber,
                nodeId,
                status
        );
    }
}