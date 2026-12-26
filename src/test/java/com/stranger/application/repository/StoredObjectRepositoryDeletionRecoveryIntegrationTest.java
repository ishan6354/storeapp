package com.stranger.application.repository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class StoredObjectRepositoryDeletionRecoveryIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");

    private static final String NODE_1 = "storage-node-1";

    private static final String CHECKSUM =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    @Autowired
    private StoredObjectRepository objectRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;


    // =========================================================
    // DATABASE CONFIGURATION
    // =========================================================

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
    }


    // =========================================================
    // TEST 1: FILTER RECOVERY CANDIDATES CORRECTLY
    // =========================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldSelectOnlyEligibleDeletionRecoveryCandidates() {

        // -----------------------------------------------------
        // 1. Create an object with no deletion lease.
        // -----------------------------------------------------

        UUID noLeaseObject = UUID.randomUUID();

        insertObject(noLeaseObject, "DELETING");


        // -----------------------------------------------------
        // 2. Create an object with an expired deletion lease.
        // -----------------------------------------------------

        UUID expiredLeaseObject = UUID.randomUUID();

        insertObject(expiredLeaseObject, "DELETING");

        setExpiredDeletionLease(expiredLeaseObject);


        // -----------------------------------------------------
        // 3. Create an object with an active deletion lease.
        // -----------------------------------------------------

        UUID activeDeletionObject = UUID.randomUUID();

        insertObject(activeDeletionObject, "DELETING");

        setActiveDeletionLease(activeDeletionObject);


        // -----------------------------------------------------
        // 4. Create an object with an active repair operation.
        // -----------------------------------------------------

        UUID activeRepairObject = UUID.randomUUID();

        insertObject(activeRepairObject, "DELETING");
        insertChunkAndReplica(activeRepairObject);

        setActiveRepairLease(activeRepairObject);


        // -----------------------------------------------------
        // 5. Create an object with an active verification operation.
        // -----------------------------------------------------

        UUID activeVerificationObject = UUID.randomUUID();

        insertObject(activeVerificationObject, "DELETING");
        insertChunkAndReplica(activeVerificationObject);

        setActiveVerificationLease(activeVerificationObject);


        // -----------------------------------------------------
        // 6. Create an object with an active cleanup operation.
        // -----------------------------------------------------

        UUID activeCleanupObject = UUID.randomUUID();

        insertObject(activeCleanupObject, "DELETING");
        insertChunkAndReplica(activeCleanupObject);

        setActiveCleanupLease(activeCleanupObject);


        // -----------------------------------------------------
        // 7. Create an ACTIVE object.
        // -----------------------------------------------------

        UUID activeObject = UUID.randomUUID();

        insertObject(activeObject, "ACTIVE");


        // -----------------------------------------------------
        // 8. Execute the real PostgreSQL repository query.
        // -----------------------------------------------------

        List<UUID> candidates =
                objectRepository.findExpiredDeletionCandidates(100);


        // -----------------------------------------------------
        // 9. Verify eligible objects are returned.
        // -----------------------------------------------------

        assertTrue(
                candidates.contains(noLeaseObject),
                "DELETING objects without a deletion lease must be selected."
        );

        assertTrue(
                candidates.contains(expiredLeaseObject),
                "DELETING objects with expired deletion leases must be selected."
        );


        // -----------------------------------------------------
        // 10. Verify objects with blocking conditions are excluded.
        // -----------------------------------------------------

        assertFalse(
                candidates.contains(activeDeletionObject),
                "Objects with active deletion leases must be excluded."
        );

        assertFalse(
                candidates.contains(activeRepairObject),
                "Objects with active repair leases must be excluded."
        );

        assertFalse(
                candidates.contains(activeVerificationObject),
                "Objects with active verification leases must be excluded."
        );

        assertFalse(
                candidates.contains(activeCleanupObject),
                "Objects with active cleanup leases must be excluded."
        );

        assertFalse(
                candidates.contains(activeObject),
                "ACTIVE objects must not be selected for deletion recovery."
        );
    }


    // =========================================================
    // TEST 2: RESPECT THE RECOVERY BATCH SIZE
    // =========================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldRespectConfiguredRecoveryBatchSize() {

        // Create three independent eligible recovery candidates.
        insertObject(UUID.randomUUID(), "DELETING");
        insertObject(UUID.randomUUID(), "DELETING");
        insertObject(UUID.randomUUID(), "DELETING");

        // Ask PostgreSQL for at most two candidates.
        List<UUID> candidates =
                objectRepository.findExpiredDeletionCandidates(2);

        assertEquals(
                2,
                candidates.size(),
                "The query must not return more objects than the batch size."
        );
    }


    // =========================================================
    // OBJECT FIXTURE
    // =========================================================

    private void insertObject(
            UUID objectId,
            String status
    ) {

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
                "deletion-recovery-test.txt",
                100L,
                status,
                "DISTRIBUTED"
        );
    }


    // =========================================================
    // CHUNK AND REPLICA FIXTURES
    // =========================================================

    private void insertChunkAndReplica(UUID objectId) {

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
                    ?, 1, ?, ?,
                    CURRENT_TIMESTAMP
                )
                """,
                objectId,
                100L,
                CHECKSUM
        );

        jdbcTemplate.update(
                """
                INSERT INTO object_chunk_replicas (
                    object_id,
                    chunk_number,
                    node_id,
                    status,
                    created_at,
                    updated_at
                )
                VALUES (
                    ?, 1, ?, ?,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP
                )
                """,
                objectId,
                NODE_1,
                "AVAILABLE"
        );
    }


    // =========================================================
    // DELETION LEASE FIXTURES
    // =========================================================

    private void setExpiredDeletionLease(UUID objectId) {

        jdbcTemplate.update(
                """
                UPDATE objects
                SET deletion_lease_token = ?,
                    deletion_lease_until =
                        CURRENT_TIMESTAMP - INTERVAL '5 minutes'
                WHERE id = ?
                """,
                UUID.randomUUID(),
                objectId
        );
    }


    private void setActiveDeletionLease(UUID objectId) {

        jdbcTemplate.update(
                """
                UPDATE objects
                SET deletion_lease_token = ?,
                    deletion_lease_until =
                        CURRENT_TIMESTAMP + INTERVAL '5 minutes'
                WHERE id = ?
                """,
                UUID.randomUUID(),
                objectId
        );
    }


    // =========================================================
    // REPLICA OPERATION LEASE FIXTURES
    // =========================================================

    private void setActiveRepairLease(UUID objectId) {

        jdbcTemplate.update(
                """
                UPDATE object_chunk_replicas
                SET repair_lease_token = ?,
                    repair_lease_until =
                        CURRENT_TIMESTAMP + INTERVAL '5 minutes'
                WHERE object_id = ?
                  AND chunk_number = 1
                  AND node_id = ?
                """,
                UUID.randomUUID(),
                objectId,
                NODE_1
        );
    }


    private void setActiveVerificationLease(UUID objectId) {

        jdbcTemplate.update(
                """
                UPDATE object_chunk_replicas
                SET verification_lease_token = ?,
                    verification_lease_until =
                        CURRENT_TIMESTAMP + INTERVAL '5 minutes'
                WHERE object_id = ?
                  AND chunk_number = 1
                  AND node_id = ?
                """,
                UUID.randomUUID(),
                objectId,
                NODE_1
        );
    }


    private void setActiveCleanupLease(UUID objectId) {

        jdbcTemplate.update(
                """
                UPDATE object_chunk_replicas
                SET cleanup_lease_token = ?,
                    cleanup_lease_until =
                        CURRENT_TIMESTAMP + INTERVAL '5 minutes'
                WHERE object_id = ?
                  AND chunk_number = 1
                  AND node_id = ?
                """,
                UUID.randomUUID(),
                objectId,
                NODE_1
        );
    }
}