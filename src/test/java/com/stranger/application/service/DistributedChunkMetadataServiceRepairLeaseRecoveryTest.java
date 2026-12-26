package com.stranger.application.service;

import com.stranger.application.domain.ChunkReplicaStatus;

import org.junit.jupiter.api.Test;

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

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers

// Load the actual metadata service instead of mocking it.
@Import(DistributedChunkMetadataService.class)
class DistributedChunkMetadataServiceRepairLeaseRecoveryTest {

    // Start an isolated PostgreSQL database for these integration tests.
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

    private static final String CHECKSUM =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    @Autowired
    private DistributedChunkMetadataService metadataService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // Configure the temporary PostgreSQL database.
    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {

        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        registry.add(
                "spring.datasource.driver-class-name",
                POSTGRES::getDriverClassName
        );

        // Apply the real StoreApp Liquibase migrations.
        registry.add("spring.liquibase.enabled", () -> true);

        registry.add(
                "spring.liquibase.change-log",
                () -> "classpath:/db/changelog/db.changelog-master.yaml"
        );

        // Keep the actual StoreApp replication factor.
        registry.add("storeapp.replication-factor", () -> 2);
    }

    // =========================================================
    // TEST 1: An expired repair lease must be recovered.
    // =========================================================

    @Test
    void recoverExpiredRepairClaims_shouldMarkExpiredPendingReplicaFailed() {

        // Arrange: create an object and its logical chunk.
        UUID objectId = createObjectAndChunk();

        UUID oldLeaseToken = UUID.randomUUID();

        // Insert a PENDING replica whose lease expired one hour ago.
        insertReplica(
                objectId,
                NODE_1,
                "PENDING",
                Instant.now().minus(Duration.ofHours(1)),
                oldLeaseToken
        );

        // Act: execute expired-lease recovery.
        int recovered = metadataService.recoverExpiredRepairClaims(50);

        // Assert: exactly one expired claim was recovered.
        assertEquals(1, recovered);

        // Retrieve the updated database record.
        ReplicaState state = findReplica(objectId, NODE_1);

        // The abandoned repair attempt must now be FAILED.
        assertEquals("FAILED", state.status());

        // The previous coordinator's ownership token must be cleared.
        assertNull(state.repairLeaseToken());

        // The expired lease timestamp must also be cleared.
        assertNull(state.repairLeaseUntil());
    }

    // =========================================================
    // TEST 2: An unexpired repair lease must remain untouched.
    // =========================================================

    @Test
    void recoverExpiredRepairClaims_shouldPreserveUnexpiredPendingReplica() {

        // Arrange: create an object and its logical chunk.
        UUID objectId = createObjectAndChunk();

        UUID leaseToken = UUID.randomUUID();

        Instant leaseUntil = Instant.now().plus(Duration.ofMinutes(30));

        // Insert a PENDING replica with an active repair lease.
        insertReplica(
                objectId,
                NODE_1,
                "PENDING",
                leaseUntil,
                leaseToken
        );

        // Act: execute recovery.
        int recovered = metadataService.recoverExpiredRepairClaims(50);

        // Assert: the active repair must not be recovered.
        assertEquals(0, recovered);

        ReplicaState state = findReplica(objectId, NODE_1);

        assertEquals("PENDING", state.status());

        assertEquals(leaseToken, state.repairLeaseToken());

        assertNotNull(state.repairLeaseUntil());

        assertTrue(state.repairLeaseUntil().toInstant().isAfter(Instant.now()));
    }

    // =========================================================
    // TEST 3: Completed or already failed replicas are ignored.
    // =========================================================

    @Test
    void recoverExpiredRepairClaims_shouldIgnoreNonPendingReplicas() {

        // Arrange: create an object and its logical chunk.
        UUID objectId = createObjectAndChunk();

        // These records deliberately have old repair timestamps.
        // Their statuses mean they are not active repair claims.
        insertReplica(
                objectId,
                NODE_1,
                "AVAILABLE",
                Instant.now().minus(Duration.ofHours(2)),
                UUID.randomUUID()
        );

        insertReplica(
                objectId,
                NODE_2,
                "FAILED",
                Instant.now().minus(Duration.ofHours(2)),
                UUID.randomUUID()
        );

        // Act: execute recovery.
        int recovered = metadataService.recoverExpiredRepairClaims(50);

        // Assert: only PENDING replicas can be recovered.
        assertEquals(0, recovered);

        assertEquals(
                "AVAILABLE",
                findReplica(objectId, NODE_1).status()
        );

        assertEquals(
                "FAILED",
                findReplica(objectId, NODE_2).status()
        );
    }

    // =========================================================
    // TEST 4: Recovery must respect the batch-size limit.
    // =========================================================

    @Test
    void recoverExpiredRepairClaims_shouldRespectBatchSize() {

        // Arrange: create one object and logical chunk.
        UUID objectId = createObjectAndChunk();

        // Create three expired repair claims with different expirations.
        insertReplica(
                objectId,
                NODE_1,
                "PENDING",
                Instant.now().minus(Duration.ofHours(3)),
                UUID.randomUUID()
        );

        insertReplica(
                objectId,
                NODE_2,
                "PENDING",
                Instant.now().minus(Duration.ofHours(2)),
                UUID.randomUUID()
        );

        insertReplica(
                objectId,
                NODE_3,
                "PENDING",
                Instant.now().minus(Duration.ofHours(1)),
                UUID.randomUUID()
        );

        // Act: allow recovery of only two claims.
        int recovered = metadataService.recoverExpiredRepairClaims(2);

        // Assert: no more than two claims were recovered.
        assertEquals(2, recovered);

        // Verify the database counts.
        Integer failedCount = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM object_chunk_replicas
                WHERE object_id = ?
                  AND status = 'FAILED'
                """,
                Integer.class,
                objectId
        );

        Integer pendingCount = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM object_chunk_replicas
                WHERE object_id = ?
                  AND status = 'PENDING'
                """,
                Integer.class,
                objectId
        );

        assertEquals(2, failedCount);
        assertEquals(1, pendingCount);
    }

    // =========================================================
    // TEST 5: A renewed lease must not be recovered.
    // =========================================================

    @Test
    void recoverExpiredRepairClaims_shouldPreserveRenewedLease() {

        // Arrange: create an object and its logical chunk.
        UUID objectId = createObjectAndChunk();

        UUID leaseToken = UUID.randomUUID();

        // Initially, this repair lease is still active.
        Instant originalLeaseUntil =
                Instant.now().plus(Duration.ofMinutes(2));

        insertReplica(
                objectId,
                NODE_1,
                "PENDING",
                originalLeaseUntil,
                leaseToken
        );

        // Renew the lease before recovery begins.
        Instant renewedLeaseUntil =
                Instant.now().plus(Duration.ofMinutes(45));

        metadataService.renewRepairLease(
                objectId,
                1,
                NODE_1,
                leaseToken,
                renewedLeaseUntil
        );

        // Act: run expired-claim recovery.
        int recovered = metadataService.recoverExpiredRepairClaims(50);

        // Assert: the renewed repair must remain active.
        assertEquals(0, recovered);

        ReplicaState state = findReplica(objectId, NODE_1);

        assertEquals("PENDING", state.status());

        // The same coordinator must retain ownership.
        assertEquals(leaseToken, state.repairLeaseToken());

        // The newer expiration must remain in place.
        assertTrue(
                state.repairLeaseUntil()
                        .toInstant()
                        .isAfter(originalLeaseUntil)
        );
    }

    // =========================================================

// =========================================================
// TEST 7: Existing repair can renew while deletion is deferred.
// =========================================================

@Test
void renewRepairLease_shouldAllowRenewalWhileDeletionIsDeferred() {

    UUID objectId = createObjectAndChunk();

    UUID repairToken = UUID.randomUUID();

    Instant originalLeaseUntil =
            Instant.now().plus(Duration.ofMinutes(5));

    insertReplica(
            objectId,
            NODE_1,
            "PENDING",
            originalLeaseUntil,
            repairToken
    );

    // Deletion started but was deferred because a repair was active.
    jdbcTemplate.update(
            """
            UPDATE objects
            SET status = 'DELETING'
            WHERE id = ?
            """,
            objectId
    );

    Instant renewedLeaseUntil =
            Instant.now().plus(Duration.ofMinutes(45));

    // The existing repair must be allowed to finish.
    assertDoesNotThrow(() ->
            metadataService.renewRepairLease(
                    objectId,
                    1,
                    NODE_1,
                    repairToken,
                    renewedLeaseUntil
            )
    );

    Timestamp storedLeaseUntil = jdbcTemplate.queryForObject(
            """
            SELECT repair_lease_until
            FROM object_chunk_replicas
            WHERE object_id = ?
              AND chunk_number = 1
              AND node_id = ?
            """,
            Timestamp.class,
            objectId,
            NODE_1
    );

    assertNotNull(storedLeaseUntil);

    assertEquals(
            renewedLeaseUntil.toEpochMilli(),
            storedLeaseUntil.getTime()
    );
}


// =========================================================
// TEST 8: Repair cannot renew after deletion acquires ownership.
// =========================================================

@Test
void renewRepairLease_shouldRejectRenewalAfterDeletionLeaseIsAcquired() {

    UUID objectId = createObjectAndChunk();

    UUID repairToken = UUID.randomUUID();

    Instant originalRepairLeaseUntil =
            Instant.now().plus(Duration.ofMinutes(5));

    insertReplica(
            objectId,
            NODE_1,
            "PENDING",
            originalRepairLeaseUntil,
            repairToken
    );

    UUID deletionToken = UUID.randomUUID();

    Instant deletionLeaseUntil =
            Instant.now().plus(Duration.ofMinutes(30));

    // Simulate a coordinator acquiring exclusive deletion ownership.
    jdbcTemplate.update(
            """
            UPDATE objects
            SET status = 'DELETING',
                deletion_lease_token = ?,
                deletion_lease_until = ?
            WHERE id = ?
            """,
            deletionToken,
            Timestamp.from(deletionLeaseUntil),
            objectId
    );

    Instant attemptedRenewal =
            Instant.now().plus(Duration.ofMinutes(45));

    assertThrows(
            com.stranger.application.exception.ObjectStateConflictException.class,
            () -> metadataService.renewRepairLease(
                    objectId,
                    1,
                    NODE_1,
                    repairToken,
                    attemptedRenewal
            )
    );

    // The original repair lease must remain unchanged.
    Timestamp storedLeaseUntil = jdbcTemplate.queryForObject(
            """
            SELECT repair_lease_until
            FROM object_chunk_replicas
            WHERE object_id = ?
              AND chunk_number = 1
              AND node_id = ?
            """,
            Timestamp.class,
            objectId,
            NODE_1
    );

    assertEquals(
            originalRepairLeaseUntil.toEpochMilli(),
            storedLeaseUntil.getTime()
    );
}

    // TEST 6: Invalid batch sizes must be rejected.
    // =========================================================

    @Test
    void recoverExpiredRepairClaims_shouldRejectInvalidBatchSize() {

        // A batch size of zero cannot process any claims.
        assertThrows(
                IllegalArgumentException.class,
                () -> metadataService.recoverExpiredRepairClaims(0)
        );

        // Negative batch sizes are also invalid.
        assertThrows(
                IllegalArgumentException.class,
                () -> metadataService.recoverExpiredRepairClaims(-1)
        );
    }

    // =========================================================
    // DATABASE FIXTURE METHODS.
    // =========================================================

    private UUID createObjectAndChunk() {

        // Give every test its own object ID.
        UUID objectId = UUID.randomUUID();

        // Insert an ACTIVE distributed object.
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
                "repair-lease-test.txt",
                100L,
                "ACTIVE",
                "DISTRIBUTED"
        );

        // Insert the logical chunk.
        jdbcTemplate.update(
                """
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
                1,
                100L,
                CHECKSUM
        );

        return objectId;
    }

    private void insertReplica(
            UUID objectId,
            String nodeId,
            String status,
            Instant leaseUntil,
            UUID leaseToken
    ) {

        // Convert Instant into a JDBC-compatible timestamp.
        Timestamp leaseTimestamp = leaseUntil == null
                ? null
                : Timestamp.from(leaseUntil);

        // Insert a physical replica with its repair-lease information.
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
                1,
                nodeId,
                status,
                leaseTimestamp,
                leaseToken
        );
    }

    private ReplicaState findReplica(UUID objectId, String nodeId) {

        // Retrieve the actual persisted repair state from PostgreSQL.
        return jdbcTemplate.queryForObject(
                """
                SELECT
                    status,
                    repair_lease_token,
                    repair_lease_until
                FROM object_chunk_replicas
                WHERE object_id = ?
                  AND chunk_number = 1
                  AND node_id = ?
                """,
                (resultSet, rowNumber) -> new ReplicaState(
                        resultSet.getString("status"),
                        resultSet.getObject("repair_lease_token", UUID.class),
                        resultSet.getTimestamp("repair_lease_until")
                ),
                objectId,
                nodeId
        );
    }

    // Stores the three database values needed by the assertions.
    private record ReplicaState(
            String status,
            UUID repairLeaseToken,
            Timestamp repairLeaseUntil
    ) {
    }
}