package com.stranger.application.service;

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

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers

// Load the real metadata service and repository implementations.
@Import(DistributedChunkMetadataService.class)
class DistributedChunkMetadataServiceVerificationLeaseTest {

    // Start an isolated PostgreSQL database.
    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");

    private static final String NODE_ID = "storage-node-1";

    private static final String CHECKSUM =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    @Autowired
    private DistributedChunkMetadataService metadataService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // Configure the temporary PostgreSQL database.
    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {

        // Connect Spring Boot to the PostgreSQL container.
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        registry.add(
                "spring.datasource.driver-class-name",
                POSTGRES::getDriverClassName
        );

        // Apply the actual StoreApp Liquibase migrations.
        registry.add("spring.liquibase.enabled", () -> true);

        registry.add(
                "spring.liquibase.change-log",
                () -> "classpath:/db/changelog/db.changelog-master.yaml"
        );

        // Configure a positive verification lease duration.
        registry.add(
                "storeapp.verification.lease-minutes",
                () -> 30
        );
    }

    // =========================================================
    // TEST 1: A replica without an existing lease can be claimed.
    // =========================================================

    @Test
    void beginReplicaVerification_shouldCreateNewLease() {

        // Arrange: create an ACTIVE object with an AVAILABLE replica.
        UUID objectId = createObjectAndReplica(
                "ACTIVE",
                "AVAILABLE",
                null,
                null,
                null,
                null,
                null,
                null
        );

        // Act: request a verification lease.
        Optional<UUID> result = metadataService.beginReplicaVerification(
                objectId,
                1,
                NODE_ID
        );

        // Assert: a new lease must be granted.
        assertTrue(result.isPresent());

        UUID newToken = result.orElseThrow();

        // Read the actual persisted verification state.
        VerificationLeaseState state = findVerificationState(objectId);

        assertEquals(newToken, state.token());

        // The lease expiration must be in the future.
        assertNotNull(state.leaseUntil());

        assertTrue(
                state.leaseUntil().toInstant().isAfter(Instant.now())
        );

        // The verification attempt timestamp must be recorded.
        assertNotNull(state.lastAttemptAt());
    }

    // =========================================================
    // TEST 2: An existing active lease cannot be taken over.
    // =========================================================

    @Test
    void beginReplicaVerification_shouldRejectActiveLease() {

        // Arrange: another coordinator currently owns verification.
        UUID oldToken = UUID.randomUUID();

        Instant oldLeaseUntil =
                Instant.now().plus(Duration.ofMinutes(15));

        UUID objectId = createObjectAndReplica(
                "ACTIVE",
                "AVAILABLE",
                oldToken,
                oldLeaseUntil,
                null,
                null,
                null,
                null
        );

        // Act: another coordinator requests a lease.
        Optional<UUID> result = metadataService.beginReplicaVerification(
                objectId,
                1,
                NODE_ID
        );

        // Assert: the existing owner must be respected.
        assertTrue(result.isEmpty());

        VerificationLeaseState state = findVerificationState(objectId);

        assertEquals(oldToken, state.token());

        assertEquals(
                oldLeaseUntil.toEpochMilli(),
                state.leaseUntil().toInstant().toEpochMilli()
        );
    }

    // =========================================================
    // TEST 3: An expired lease can be taken over.
    // =========================================================

    @Test
    void beginReplicaVerification_shouldTakeOverExpiredLease() {

        // Arrange: simulate a coordinator that stopped renewing.
        UUID oldToken = UUID.randomUUID();

        Instant expiredLeaseUntil =
                Instant.now().minus(Duration.ofMinutes(5));

        UUID objectId = createObjectAndReplica(
                "ACTIVE",
                "AVAILABLE",
                oldToken,
                expiredLeaseUntil,
                null,
                null,
                null,
                null
        );

        // Act: another coordinator requests verification.
        Optional<UUID> result = metadataService.beginReplicaVerification(
                objectId,
                1,
                NODE_ID
        );

        // Assert: the expired lease can be claimed again.
        assertTrue(result.isPresent());

        UUID newToken = result.orElseThrow();

        // The new coordinator must receive a different token.
        assertNotEquals(oldToken, newToken);

        // Verify the new token and expiration in PostgreSQL.
        VerificationLeaseState state = findVerificationState(objectId);

        assertEquals(newToken, state.token());

        assertNotNull(state.leaseUntil());

        Instant newLeaseUntil = state.leaseUntil().toInstant();

        // The replacement lease must be valid.
        assertTrue(
                newLeaseUntil.isAfter(Instant.now().plusSeconds(60))
        );

        // It should be close to the configured 30-minute duration.
        assertTrue(
                newLeaseUntil.isBefore(
                        Instant.now().plus(Duration.ofMinutes(31))
                )
        );
    }

    // =========================================================
    // TEST 4: An active repair lease blocks verification.
    // =========================================================

    @Test
    void beginReplicaVerification_shouldRejectActiveRepairLease() {

        // Arrange: create an AVAILABLE replica with an active repair lease.
        UUID repairToken = UUID.randomUUID();

        Instant repairLeaseUntil =
                Instant.now().plus(Duration.ofMinutes(15));

        UUID objectId = createObjectAndReplica(
                "ACTIVE",
                "AVAILABLE",
                null,
                null,
                repairToken,
                repairLeaseUntil,
                null,
                null
        );

        // Act: attempt to begin verification.
        Optional<UUID> result = metadataService.beginReplicaVerification(
                objectId,
                1,
                NODE_ID
        );

        // Assert: verification must not overlap repair.
        assertTrue(result.isEmpty());

        VerificationLeaseState state = findVerificationState(objectId);

        assertNull(state.token());
        assertNull(state.leaseUntil());
    }

    // =========================================================
    // TEST 5: An active cleanup lease blocks verification.
    // =========================================================

    @Test
    void beginReplicaVerification_shouldRejectActiveCleanupLease() {

        // Arrange: simulate an active cleanup operation.
        UUID cleanupToken = UUID.randomUUID();

        Instant cleanupLeaseUntil =
                Instant.now().plus(Duration.ofMinutes(15));

        UUID objectId = createObjectAndReplica(
                "ACTIVE",
                "AVAILABLE",
                null,
                null,
                null,
                null,
                cleanupToken,
                cleanupLeaseUntil
        );

        // Act: attempt to start verification.
        Optional<UUID> result = metadataService.beginReplicaVerification(
                objectId,
                1,
                NODE_ID
        );

        // Assert: cleanup ownership must be respected.
        assertTrue(result.isEmpty());

        VerificationLeaseState state = findVerificationState(objectId);

        assertNull(state.token());
        assertNull(state.leaseUntil());
    }

    // =========================================================
    // TEST 6: An object undergoing deletion cannot be verified.
    // =========================================================

    @Test
    void beginReplicaVerification_shouldRejectDeletingObject() {

        // Arrange: object deletion has already started.
        UUID objectId = createObjectAndReplica(
                "DELETING",
                "AVAILABLE",
                null,
                null,
                null,
                null,
                null,
                null
        );

        // Act: attempt to begin verification.
        Optional<UUID> result = metadataService.beginReplicaVerification(
                objectId,
                1,
                NODE_ID
        );

        // Assert: no new verification operation is permitted.
        assertTrue(result.isEmpty());

        VerificationLeaseState state = findVerificationState(objectId);

        assertNull(state.token());
        assertNull(state.leaseUntil());
    }

    // =========================================================
    // TEST 7: A non-AVAILABLE replica cannot be verified.
    // =========================================================

    @Test
    void beginReplicaVerification_shouldRejectNonAvailableReplica() {

        // Arrange: create a CORRUPT replica.
        UUID objectId = createObjectAndReplica(
                "ACTIVE",
                "CORRUPT",
                null,
                null,
                null,
                null,
                null,
                null
        );

        // Act: attempt verification.
        Optional<UUID> result = metadataService.beginReplicaVerification(
                objectId,
                1,
                NODE_ID
        );

        // Assert: only AVAILABLE replicas may be verified.
        assertTrue(result.isEmpty());

        VerificationLeaseState state = findVerificationState(objectId);

        assertNull(state.token());
        assertNull(state.leaseUntil());
    }

    // =========================================================
    // TEST 8: A missing replica cannot be claimed.
    // =========================================================

    @Test
    void beginReplicaVerification_shouldRejectMissingReplicaRecord() {

        // Arrange: create an ACTIVE object and logical chunk,
        // but deliberately do not create a replica record.
        UUID objectId = createObjectAndChunk("ACTIVE");

        // Act: attempt to verify the nonexistent replica.
        Optional<UUID> result = metadataService.beginReplicaVerification(
                objectId,
                1,
                NODE_ID
        );

        // Assert: no verification lease can be created.
        assertTrue(result.isEmpty());
    }

    // =========================================================

// =========================================================
// TEST 9: Existing verification can renew while deletion is deferred.
// =========================================================

@Test
void renewReplicaVerificationLease_shouldAllowRenewalWhileDeletionIsDeferred() {

    UUID verificationToken = UUID.randomUUID();

    Instant originalLeaseUntil =
            Instant.now().plus(Duration.ofMinutes(5));

    UUID objectId = createObjectAndReplica(
            "DELETING",
            "AVAILABLE",
            verificationToken,
            originalLeaseUntil,
            null,
            null,
            null,
            null
    );

    // No deletion lease means the previous deletion attempt was deferred.
    boolean renewed = metadataService.renewReplicaVerificationLease(
            objectId,
            1,
            NODE_ID,
            verificationToken
    );

    assertTrue(renewed);

    VerificationLeaseState state =
            findVerificationState(objectId);

    assertEquals(verificationToken, state.token());

    assertTrue(
            state.leaseUntil().toInstant().isAfter(originalLeaseUntil)
    );
}


// =========================================================
// TEST 10: Verification cannot renew after deletion acquires ownership.
// =========================================================

@Test
void renewReplicaVerificationLease_shouldRejectRenewalAfterDeletionLeaseIsAcquired() {

    UUID verificationToken = UUID.randomUUID();

    Instant originalLeaseUntil =
            Instant.now().plus(Duration.ofMinutes(5));

    UUID objectId = createObjectAndReplica(
            "DELETING",
            "AVAILABLE",
            verificationToken,
            originalLeaseUntil,
            null,
            null,
            null,
            null
    );

    UUID deletionToken = UUID.randomUUID();

    Instant deletionLeaseUntil =
            Instant.now().plus(Duration.ofMinutes(30));

    // Simulate an active deletion lease.
    jdbcTemplate.update(
            """
            UPDATE objects
            SET deletion_lease_token = ?,
                deletion_lease_until = ?
            WHERE id = ?
            """,
            deletionToken,
            java.sql.Timestamp.from(deletionLeaseUntil),
            objectId
    );

    boolean renewed = metadataService.renewReplicaVerificationLease(
            objectId,
            1,
            NODE_ID,
            verificationToken
    );

    assertFalse(renewed);

    // The previous verification ownership must remain unchanged.
    VerificationLeaseState state =
            findVerificationState(objectId);

    assertEquals(verificationToken, state.token());

    assertEquals(
            originalLeaseUntil.toEpochMilli(),
            state.leaseUntil().getTime()
    );
}

    // =========================================================
    // DATABASE-LEVEL VERIFICATION FENCING TESTS
    // =========================================================

    @Test
    void markReplicaVerified_shouldRejectStaleLeaseTokenAfterTakeover() {

        UUID oldToken = UUID.randomUUID();
        UUID currentToken = UUID.randomUUID();

        UUID objectId = createObjectAndReplica(
                "ACTIVE", "AVAILABLE",
                currentToken, Instant.now().plus(Duration.ofMinutes(15)),
                null, null, null, null
        );

        assertFalse(metadataService.markReplicaVerified(
                objectId, 1, NODE_ID, oldToken
        ));

        assertEquals(currentToken, findVerificationState(objectId).token());
        assertEquals("AVAILABLE", findReplicaStatus(objectId));
    }

    @Test
    void markReplicaMissing_shouldRejectStaleLeaseTokenAfterTakeover() {

        UUID oldToken = UUID.randomUUID();
        UUID currentToken = UUID.randomUUID();

        UUID objectId = createObjectAndReplica(
                "ACTIVE", "AVAILABLE",
                currentToken, Instant.now().plus(Duration.ofMinutes(15)),
                null, null, null, null
        );

        assertFalse(metadataService.markReplicaMissing(
                objectId, 1, NODE_ID, oldToken
        ));

        assertEquals(currentToken, findVerificationState(objectId).token());
        assertEquals("AVAILABLE", findReplicaStatus(objectId));
    }

    @Test
    void markReplicaCorrupt_shouldRejectStaleLeaseTokenAfterTakeover() {

        UUID oldToken = UUID.randomUUID();
        UUID currentToken = UUID.randomUUID();

        UUID objectId = createObjectAndReplica(
                "ACTIVE", "AVAILABLE",
                currentToken, Instant.now().plus(Duration.ofMinutes(15)),
                null, null, null, null
        );

        assertFalse(metadataService.markReplicaCorrupt(
                objectId, 1, NODE_ID, oldToken
        ));

        assertEquals(currentToken, findVerificationState(objectId).token());
        assertEquals("AVAILABLE", findReplicaStatus(objectId));
    }

    @Test
    void markReplicaVerified_shouldRejectExpiredLease() {

        UUID token = UUID.randomUUID();

        UUID objectId = createObjectAndReplica(
                "ACTIVE", "AVAILABLE",
                token, Instant.now().minus(Duration.ofMinutes(5)),
                null, null, null, null
        );

        assertFalse(metadataService.markReplicaVerified(
                objectId, 1, NODE_ID, token
        ));

        assertEquals(token, findVerificationState(objectId).token());
        assertEquals("AVAILABLE", findReplicaStatus(objectId));
    }

    @Test
    void markReplicaMissing_shouldRejectExpiredLease() {

        UUID token = UUID.randomUUID();

        UUID objectId = createObjectAndReplica(
                "ACTIVE", "AVAILABLE",
                token, Instant.now().minus(Duration.ofMinutes(5)),
                null, null, null, null
        );

        assertFalse(metadataService.markReplicaMissing(
                objectId, 1, NODE_ID, token
        ));

        assertEquals(token, findVerificationState(objectId).token());
        assertEquals("AVAILABLE", findReplicaStatus(objectId));
    }

    @Test
    void markReplicaCorrupt_shouldRejectExpiredLease() {

        UUID token = UUID.randomUUID();

        UUID objectId = createObjectAndReplica(
                "ACTIVE", "AVAILABLE",
                token, Instant.now().minus(Duration.ofMinutes(5)),
                null, null, null, null
        );

        assertFalse(metadataService.markReplicaCorrupt(
                objectId, 1, NODE_ID, token
        ));

        assertEquals(token, findVerificationState(objectId).token());
        assertEquals("AVAILABLE", findReplicaStatus(objectId));
    }

    @Test
    void releaseReplicaVerification_shouldNotReleaseAnotherCoordinatorsLease() {

        UUID oldToken = UUID.randomUUID();
        UUID currentToken = UUID.randomUUID();

        UUID objectId = createObjectAndReplica(
                "ACTIVE", "AVAILABLE",
                currentToken, Instant.now().plus(Duration.ofMinutes(15)),
                null, null, null, null
        );

        assertFalse(metadataService.releaseReplicaVerification(
                objectId, 1, NODE_ID, oldToken
        ));

        assertEquals(currentToken, findVerificationState(objectId).token());
    }
    // DATABASE FIXTURE METHODS.
    // =========================================================

    private UUID createObjectAndChunk(String objectStatus) {

        // Generate a unique object identifier for each test.
        UUID objectId = UUID.randomUUID();

        // Insert the parent object.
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
                "verification-lease-test.txt",
                100L,
                objectStatus,
                "DISTRIBUTED"
        );

        // Insert the logical chunk referenced by the replica.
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

    private UUID createObjectAndReplica(
            String objectStatus,
            String replicaStatus,
            UUID verificationToken,
            Instant verificationUntil,
            UUID repairToken,
            Instant repairUntil,
            UUID cleanupToken,
            Instant cleanupUntil
    ) {

        // Create the parent object and logical chunk.
        UUID objectId = createObjectAndChunk(objectStatus);

        // Insert the replica with its initial lease information.
        jdbcTemplate.update(
                """
                INSERT INTO object_chunk_replicas (
                    object_id,
                    chunk_number,
                    node_id,
                    status,
                    created_at,
                    updated_at,
                    verification_lease_token,
                    verification_lease_until,
                    repair_lease_token,
                    repair_lease_until,
                    cleanup_lease_token,
                    cleanup_lease_until
                )
                VALUES (
                    ?, ?, ?, ?,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP,
                    ?, ?, ?, ?, ?, ?
                )
                """,
                objectId,
                1,
                NODE_ID,
                replicaStatus,

                // IMPORTANT: UUID first, timestamp second.
                verificationToken,
                toTimestamp(verificationUntil),

                // Repair lease UUID first, timestamp second.
                repairToken,
                toTimestamp(repairUntil),

                // Cleanup lease UUID first, timestamp second.
                cleanupToken,
                toTimestamp(cleanupUntil)
        );

        return objectId;
    }

    private Timestamp toTimestamp(Instant instant) {

        // Convert an optional Instant into a JDBC timestamp.
        return instant == null
                ? null
                : Timestamp.from(instant);
    }

    private String findReplicaStatus(UUID objectId) {

        return jdbcTemplate.queryForObject(
                """
                SELECT status
                FROM object_chunk_replicas
                WHERE object_id = ?
                  AND chunk_number = 1
                  AND node_id = ?
                """,
                String.class,
                objectId,
                NODE_ID
        );
    }
    private VerificationLeaseState findVerificationState(UUID objectId) {

        // Read the persisted verification ownership information.
        return jdbcTemplate.queryForObject(
                """
                SELECT
                    verification_lease_token,
                    verification_lease_until,
                    last_verification_attempt_at
                FROM object_chunk_replicas
                WHERE object_id = ?
                  AND chunk_number = 1
                  AND node_id = ?
                """,
                (resultSet, rowNumber) -> new VerificationLeaseState(
                        resultSet.getObject(
                                "verification_lease_token",
                                UUID.class
                        ),
                        resultSet.getTimestamp(
                                "verification_lease_until"
                        ),
                        resultSet.getTimestamp(
                                "last_verification_attempt_at"
                        )
                ),
                objectId,
                NODE_ID
        );
    }

    // Holds the verification lease state read from PostgreSQL.
    private record VerificationLeaseState(
            UUID token,
            Timestamp leaseUntil,
            Timestamp lastAttemptAt
    ) {
    }
}