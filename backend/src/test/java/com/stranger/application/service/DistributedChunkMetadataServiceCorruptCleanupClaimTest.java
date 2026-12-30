package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;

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
@Import(DistributedChunkMetadataService.class)
class DistributedChunkMetadataServiceCorruptCleanupClaimTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");

    private static final String SOURCE_NODE = "storage-node-1";
    private static final String TARGET_NODE = "storage-node-3";

    private static final String CHECKSUM =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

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
                "storeapp.verification.lease-minutes",
                () -> 30
        );
    }

    // =========================================================
    // SUCCESSFUL CLAIM
    // =========================================================

    @Test
    void claimCorruptReplicaCleanup_shouldRequireVerifiedAlternate() {

        UUID objectId = createObjectAndChunk();

        UUID verificationToken = UUID.randomUUID();

        insertReplica(
                objectId,
                SOURCE_NODE,
                "AVAILABLE",
                verificationToken,
                futureLease(),
                recentAttempt(),
                recentVerification(),
                null,
                null
        );

        insertReplica(
                objectId,
                TARGET_NODE,
                "CORRUPT",
                null,
                null,
                null,
                null,
                null,
                null
        );

        Optional<UUID> result = metadataService.claimCorruptReplicaCleanup(
                objectId,
                1,
                TARGET_NODE,
                SOURCE_NODE,
                verificationToken,
                futureLease()
        );

        assertTrue(result.isPresent());

        // The source verification lease must remain active.
        assertEquals(
                verificationToken,
                findUuid(
                        objectId,
                        SOURCE_NODE,
                        "verification_lease_token"
                )
        );

        // The target must receive its own independent cleanup lease.
        assertEquals(
                result.orElseThrow(),
                findUuid(
                        objectId,
                        TARGET_NODE,
                        "cleanup_lease_token"
                )
        );

        assertEquals(
                "CORRUPT",
                findStatus(objectId, TARGET_NODE)
        );
    }

    // =========================================================
    // ALTERNATE VERIFICATION VALIDATION
    // =========================================================

    @Test
    void claimCorruptReplicaCleanup_shouldRejectAlternateWithoutSuccessfulVerification() {

        UUID objectId = createObjectAndChunk();

        UUID token = UUID.randomUUID();

        insertReplica(
                objectId,
                SOURCE_NODE,
                "AVAILABLE",
                token,
                futureLease(),
                recentAttempt(),
                null,
                null,
                null
        );

        insertReplica(
                objectId,
                TARGET_NODE,
                "CORRUPT",
                null,
                null,
                null,
                null,
                null,
                null
        );

        assertClaimRejected(objectId, token);
    }

    @Test
    void claimCorruptReplicaCleanup_shouldRejectWrongVerificationToken() {

        UUID objectId = createObjectAndChunk();

        UUID actualToken = UUID.randomUUID();

        insertVerifiedSource(objectId, actualToken);
        insertCorruptTarget(objectId);

        assertClaimRejected(objectId, UUID.randomUUID());

        assertNull(
                findUuid(
                        objectId,
                        TARGET_NODE,
                        "cleanup_lease_token"
                )
        );
    }

    @Test
    void claimCorruptReplicaCleanup_shouldRejectExpiredVerificationLease() {

        UUID objectId = createObjectAndChunk();

        UUID token = UUID.randomUUID();

        insertReplica(
                objectId,
                SOURCE_NODE,
                "AVAILABLE",
                token,
                Instant.now().minusSeconds(60),
                recentAttempt(),
                recentVerification(),
                null,
                null
        );

        insertCorruptTarget(objectId);

        assertClaimRejected(objectId, token);
    }

    @Test
    void claimCorruptReplicaCleanup_shouldRejectReplicaVerifiedBeforeCurrentAttempt() {

        UUID objectId = createObjectAndChunk();

        UUID token = UUID.randomUUID();

        insertReplica(
                objectId,
                SOURCE_NODE,
                "AVAILABLE",
                token,
                futureLease(),
                Instant.now().minusSeconds(10),
                Instant.now().minusSeconds(30),
                null,
                null
        );

        insertCorruptTarget(objectId);

        assertClaimRejected(objectId, token);
    }

    @Test
    void claimCorruptReplicaCleanup_shouldRejectCorruptAlternate() {

        UUID objectId = createObjectAndChunk();

        UUID token = UUID.randomUUID();

        insertReplica(
                objectId,
                SOURCE_NODE,
                "CORRUPT",
                token,
                futureLease(),
                recentAttempt(),
                recentVerification(),
                null,
                null
        );

        insertCorruptTarget(objectId);

        assertClaimRejected(objectId, token);
    }

    @Test
    void claimCorruptReplicaCleanup_shouldRejectMissingAlternate() {

        UUID objectId = createObjectAndChunk();

        UUID token = UUID.randomUUID();

        insertCorruptTarget(objectId);

        assertClaimRejected(objectId, token);
    }

    @Test
    void claimCorruptReplicaCleanup_shouldRejectSameNodeAsAlternate() {

        UUID objectId = createObjectAndChunk();

        UUID token = UUID.randomUUID();

        insertVerifiedSource(objectId, token);
        insertCorruptTarget(objectId);

        Optional<UUID> result = metadataService.claimCorruptReplicaCleanup(
                objectId,
                1,
                TARGET_NODE,
                TARGET_NODE,
                token,
                futureLease()
        );

        assertTrue(result.isEmpty());
    }

    // =========================================================
    // TARGET REPLICA VALIDATION
    // =========================================================

    @Test
    void claimCorruptReplicaCleanup_shouldRejectNonCorruptTarget() {

        UUID objectId = createObjectAndChunk();

        UUID token = UUID.randomUUID();

        insertVerifiedSource(objectId, token);

        insertReplica(
                objectId,
                TARGET_NODE,
                "AVAILABLE",
                null,
                null,
                null,
                null,
                null,
                null
        );

        assertClaimRejected(objectId, token);
    }

    @Test
    void claimCorruptReplicaCleanup_shouldRejectTargetWithActiveCleanupLease() {

        UUID objectId = createObjectAndChunk();

        UUID verificationToken = UUID.randomUUID();
        UUID existingCleanupToken = UUID.randomUUID();

        insertVerifiedSource(objectId, verificationToken);

        insertReplica(
                objectId,
                TARGET_NODE,
                "CORRUPT",
                null,
                null,
                null,
                null,
                existingCleanupToken,
                futureLease()
        );

        Optional<UUID> result = metadataService.claimCorruptReplicaCleanup(
                objectId,
                1,
                TARGET_NODE,
                SOURCE_NODE,
                verificationToken,
                futureLease()
        );

        assertTrue(result.isEmpty());

        // The existing cleanup lease must remain unchanged.

        assertEquals(
                existingCleanupToken,
                findUuid(
                        objectId,
                        TARGET_NODE,
                        "cleanup_lease_token"
                )
        );
    }

    // =========================================================
    // VERIFIED-LEASE RETENTION
    // =========================================================

    @Test
    void markReplicaVerifiedForCorruptCleanup_shouldRetainVerificationLease() {

        UUID objectId = createObjectAndChunk();

        UUID token = UUID.randomUUID();

        Instant leaseUntil = futureLease();

        insertReplica(
                objectId,
                SOURCE_NODE,
                "AVAILABLE",
                token,
                leaseUntil,
                recentAttempt(),
                null,
                null,
                null
        );

        boolean marked = metadataService.markReplicaVerifiedForCorruptCleanup(
                objectId,
                1,
                SOURCE_NODE,
                token
        );

        assertTrue(marked);

        // The verification ownership must not be released.
        assertEquals(
                token,
                findUuid(
                        objectId,
                        SOURCE_NODE,
                        "verification_lease_token"
                )
        );

        assertNotNull(
                findTimestamp(
                        objectId,
                        SOURCE_NODE,
                        "last_verified_at"
                )
        );

        assertNotNull(
                findTimestamp(
                        objectId,
                        SOURCE_NODE,
                        "verification_lease_until"
                )
        );
    }

    @Test
    void markReplicaVerifiedForCorruptCleanup_shouldRejectWrongToken() {

        UUID objectId = createObjectAndChunk();

        UUID actualToken = UUID.randomUUID();

        insertReplica(
                objectId,
                SOURCE_NODE,
                "AVAILABLE",
                actualToken,
                futureLease(),
                recentAttempt(),
                null,
                null,
                null
        );

        boolean marked = metadataService.markReplicaVerifiedForCorruptCleanup(
                objectId,
                1,
                SOURCE_NODE,
                UUID.randomUUID()
        );

        assertFalse(marked);

        assertNull(
                findTimestamp(
                        objectId,
                        SOURCE_NODE,
                        "last_verified_at"
                )
        );
    }

    @Test
    void markReplicaVerifiedForCorruptCleanup_shouldRejectExpiredLease() {

        UUID objectId = createObjectAndChunk();

        UUID token = UUID.randomUUID();

        insertReplica(
                objectId,
                SOURCE_NODE,
                "AVAILABLE",
                token,
                Instant.now().minusSeconds(60),
                recentAttempt(),
                null,
                null,
                null
        );

        boolean marked = metadataService.markReplicaVerifiedForCorruptCleanup(
                objectId,
                1,
                SOURCE_NODE,
                token
        );

        assertFalse(marked);

        assertNull(
                findTimestamp(
                        objectId,
                        SOURCE_NODE,
                        "last_verified_at"
                )
        );
    }

    // =========================================================
    // OBJECT LIFECYCLE VALIDATION
    // =========================================================

    @Test
    void claimCorruptReplicaCleanup_shouldRejectDeletingObject() {

        UUID objectId = createObjectAndChunk("DELETING");

        UUID token = UUID.randomUUID();

        insertVerifiedSource(objectId, token);
        insertCorruptTarget(objectId);

        assertClaimRejected(objectId, token);
    }

    // =========================================================
    // FIXTURE HELPERS
    // =========================================================

    private UUID createObjectAndChunk() {
        return createObjectAndChunk("ACTIVE");
    }

    private UUID createObjectAndChunk(String objectStatus) {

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
                "corrupt-cleanup-test.bin",
                100L,
                objectStatus,
                "DISTRIBUTED"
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

    private void insertVerifiedSource(
            UUID objectId,
            UUID token
    ) {
        insertReplica(
                objectId,
                SOURCE_NODE,
                "AVAILABLE",
                token,
                futureLease(),
                recentAttempt(),
                recentVerification(),
                null,
                null
        );
    }

    private void insertCorruptTarget(UUID objectId) {
        insertReplica(
                objectId,
                TARGET_NODE,
                "CORRUPT",
                null,
                null,
                null,
                null,
                null,
                null
        );
    }

    private void insertReplica(
            UUID objectId,
            String nodeId,
            String status,
            UUID verificationToken,
            Instant verificationUntil,
            Instant lastAttemptAt,
            Instant lastVerifiedAt,
            UUID cleanupToken,
            Instant cleanupUntil
    ) {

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
                    last_verification_attempt_at,
                    last_verified_at,
                    repair_lease_token,
                    repair_lease_until,
                    cleanup_lease_token,
                    cleanup_lease_until
                )
                VALUES (
                    ?, ?, ?, ?,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP,
                    ?, ?, ?, ?,
                    NULL, NULL,
                    ?, ?
                )
                """,
                objectId,
                1,
                nodeId,
                status,
                verificationToken,
                toTimestamp(verificationUntil),
                toTimestamp(lastAttemptAt),
                toTimestamp(lastVerifiedAt),
                cleanupToken,
                toTimestamp(cleanupUntil)
        );
    }

    private void assertClaimRejected(
            UUID objectId,
            UUID verificationToken
    ) {

        Optional<UUID> result = metadataService.claimCorruptReplicaCleanup(
                objectId,
                1,
                TARGET_NODE,
                SOURCE_NODE,
                verificationToken,
                futureLease()
        );

        assertTrue(result.isEmpty());

        assertNull(
                findUuid(
                        objectId,
                        TARGET_NODE,
                        "cleanup_lease_token"
                )
        );
    }

    private Instant futureLease() {
        return Instant.now().plus(Duration.ofMinutes(15));
    }

    private Instant recentAttempt() {
        return Instant.now().minusSeconds(30);
    }

    private Instant recentVerification() {
        return Instant.now().minusSeconds(10);
    }

    private Timestamp toTimestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private UUID findUuid(
            UUID objectId,
            String nodeId,
            String column
    ) {
        return jdbcTemplate.queryForObject(
                """
                SELECT %s
                FROM object_chunk_replicas
                WHERE object_id = ?
                  AND chunk_number = 1
                  AND node_id = ?
                """.formatted(column),
                UUID.class,
                objectId,
                nodeId
        );
    }

    private Timestamp findTimestamp(
            UUID objectId,
            String nodeId,
            String column
    ) {
        return jdbcTemplate.queryForObject(
                """
                SELECT %s
                FROM object_chunk_replicas
                WHERE object_id = ?
                  AND chunk_number = 1
                  AND node_id = ?
                """.formatted(column),
                Timestamp.class,
                objectId,
                nodeId
        );
    }

    private String findStatus(UUID objectId, String nodeId) {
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
                nodeId
        );
    }
}