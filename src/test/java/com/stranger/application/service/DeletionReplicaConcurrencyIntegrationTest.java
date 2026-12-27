package com.stranger.application.service;

import com.stranger.application.ai.rag.service.RagObjectDeletionService;

import com.stranger.application.repository.StoredObjectRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.time.Instant;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers

// Load the actual production services and repository implementations.
@Import({
        DistributedChunkMetadataService.class,
        ObjectDeletionCoordinatorService.class
})

// Each test manages its own independent database transactions.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DeletionReplicaConcurrencyIntegrationTest {

    // Use an isolated PostgreSQL 16 database.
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

    private static final Set<String> HEALTHY_NODES =
            Set.of(NODE_1, NODE_2, NODE_3);

    private static final int REPLICATION_FACTOR = 2;

    private static final String CHECKSUM =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    @Autowired
    private DistributedChunkMetadataService metadataService;

    @Autowired
    private ObjectDeletionCoordinatorService deletionService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockitoBean
    private RagObjectDeletionService ragObjectDeletionService;


    // =========================================================
    // POSTGRESQL CONFIGURATION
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

        // Run StoreApp's actual database migrations.
        registry.add("spring.liquibase.enabled", () -> true);

        registry.add(
                "spring.liquibase.change-log",
                () -> "classpath:/db/changelog/db.changelog-master.yaml"
        );

        registry.add(
                "storeapp.deletion.lease-minutes",
                () -> 30
        );
    }


    // =========================================================
    // TEST 1: REPAIR ACQUIRES THE PARENT LOCK FIRST
    // =========================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void deletionShouldDeferWhenRepairAcquiresParentLockFirst()
            throws Exception {

        UUID objectId = UUID.randomUUID();

        // Create an ACTIVE object with one available replica.
        insertObject(objectId);
        insertChunk(objectId);
        insertReplica(objectId, NODE_1);

        // The repair transaction signals when it has claimed ownership.
        CountDownLatch repairClaimed = new CountDownLatch(1);

        // Keep the repair transaction open until deletion has attempted
        // to acquire the same parent-object lock.
        CountDownLatch allowRepairCommit = new CountDownLatch(1);

        CountDownLatch deletionAttemptStarted = new CountDownLatch(1);

        ExecutorService executor = Executors.newFixedThreadPool(2);

        TransactionTemplate repairTransaction =
                new TransactionTemplate(transactionManager);

        try {

            // -------------------------------------------------
            // TRANSACTION A: CLAIM REPAIR AND HOLD PARENT LOCK
            // -------------------------------------------------

            Future<Optional<UUID>> repairFuture = executor.submit(() ->

                    repairTransaction.execute(status -> {

                        Optional<UUID> repairToken =
                                claimRepair(objectId);

                        assertTrue(
                                repairToken.isPresent(),
                                "Repair should acquire its ownership lease."
                        );

                        // The parent and replica locks are still held
                        // because the outer transaction has not committed.
                        repairClaimed.countDown();

                        awaitLatch(allowRepairCommit);

                        return repairToken;
                    })
            );

            assertTrue(
                    repairClaimed.await(10, TimeUnit.SECONDS),
                    "Repair transaction should acquire its lease."
            );


            // -------------------------------------------------
            // TRANSACTION B: ATTEMPT DELETION
            // -------------------------------------------------

            Future<Optional<UUID>> deletionFuture = executor.submit(() -> {

                deletionAttemptStarted.countDown();

                // This call must wait for Transaction A's parent lock.
                return deletionService.beginDeletion(objectId);
            });

            assertTrue(
                    deletionAttemptStarted.await(5, TimeUnit.SECONDS),
                    "Deletion transaction should start."
            );

            /*
             * Deletion must not complete while the repair transaction
             * still owns the parent-object lock.
             */
            assertThrows(
                    TimeoutException.class,
                    () -> deletionFuture.get(
                            500,
                            TimeUnit.MILLISECONDS
                    ),
                    "Deletion must wait for the repair transaction."
            );


            // -------------------------------------------------
            // RELEASE TRANSACTION A
            // -------------------------------------------------

            allowRepairCommit.countDown();

            Optional<UUID> repairToken =
                    repairFuture.get(10, TimeUnit.SECONDS);

            Optional<UUID> deletionToken =
                    deletionFuture.get(10, TimeUnit.SECONDS);


            // -------------------------------------------------
            // VERIFY FINAL DATABASE STATE
            // -------------------------------------------------

            assertTrue(
                    repairToken.isPresent(),
                    "Repair ownership should remain valid."
            );

            assertTrue(
                    deletionToken.isEmpty(),
                    "Deletion must be deferred because repair is active."
            );

            assertEquals(
                    "DELETING",
                    findObjectStatus(objectId)
            );

            // The committed repair lease must still exist.
            assertEquals(
                    repairToken.get(),
                    findRepairLeaseToken(objectId, NODE_2)
            );

            assertEquals(
                    1,
                    countActiveRepairLeases(objectId),
                    "The repair lease must remain active."
            );

            // Deletion must not have acquired its own lease.
            assertEquals(
                    0,
                    countDeletionLeases(objectId)
            );

        } finally {

            // Always release the repair transaction, even if an assertion fails.
            allowRepairCommit.countDown();

            executor.shutdownNow();

            assertTrue(
                    executor.awaitTermination(5, TimeUnit.SECONDS),
                    "Concurrency-test threads must terminate."
            );
        }
    }


    // =========================================================
    // TEST 2: DELETION ACQUIRES THE PARENT LOCK FIRST
    // =========================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void repairShouldBeRejectedWhenDeletionAcquiresParentLockFirst()
            throws Exception {

        UUID objectId = UUID.randomUUID();

        // Create an ACTIVE distributed object.
        insertObject(objectId);
        insertChunk(objectId);
        insertReplica(objectId, NODE_1);

        CountDownLatch deletionLeaseAcquired = new CountDownLatch(1);

        CountDownLatch allowDeletionCommit = new CountDownLatch(1);

        CountDownLatch repairAttemptStarted = new CountDownLatch(1);

        ExecutorService executor = Executors.newFixedThreadPool(2);

        TransactionTemplate deletionTransaction =
                new TransactionTemplate(transactionManager);

        try {

            // -------------------------------------------------
            // TRANSACTION A: ACQUIRE DELETION OWNERSHIP
            // -------------------------------------------------

            Future<Optional<UUID>> deletionFuture = executor.submit(() ->

                    deletionTransaction.execute(status -> {

                        Optional<UUID> deletionToken =
                                deletionService.beginDeletion(objectId);

                        assertTrue(
                                deletionToken.isPresent(),
                                "Deletion should acquire its ownership lease."
                        );

                        // Keep the outer transaction open.
                        // beginDeletion() joins this existing transaction.
                        deletionLeaseAcquired.countDown();

                        awaitLatch(allowDeletionCommit);

                        return deletionToken;
                    })
            );

            assertTrue(
                    deletionLeaseAcquired.await(10, TimeUnit.SECONDS),
                    "Deletion should acquire its lease."
            );


            // -------------------------------------------------
            // TRANSACTION B: ATTEMPT REPAIR
            // -------------------------------------------------

            Future<Optional<UUID>> repairFuture = executor.submit(() -> {

                repairAttemptStarted.countDown();

                // This method must wait for Transaction A's parent lock.
                return claimRepair(objectId);
            });

            assertTrue(
                    repairAttemptStarted.await(5, TimeUnit.SECONDS),
                    "Repair transaction should start."
            );

            /*
             * Repair must remain blocked while deletion still owns
             * the parent-object database lock.
             */
            assertThrows(
                    TimeoutException.class,
                    () -> repairFuture.get(
                            500,
                            TimeUnit.MILLISECONDS
                    ),
                    "Repair must wait for deletion's parent-object lock."
            );


            // -------------------------------------------------
            // RELEASE TRANSACTION A
            // -------------------------------------------------

            allowDeletionCommit.countDown();

            Optional<UUID> deletionToken =
                    deletionFuture.get(10, TimeUnit.SECONDS);

            Optional<UUID> repairToken =
                    repairFuture.get(10, TimeUnit.SECONDS);


            // -------------------------------------------------
            // VERIFY FINAL DATABASE STATE
            // -------------------------------------------------

            assertTrue(
                    deletionToken.isPresent(),
                    "Deletion should retain its ownership token."
            );

            assertTrue(
                    repairToken.isEmpty(),
                    "Repair must be rejected after deletion begins."
            );

            assertEquals(
                    "DELETING",
                    findObjectStatus(objectId)
            );

            // Verify that the persisted deletion token matches
            // the coordinator that acquired ownership.
            assertEquals(
                    deletionToken.get(),
                    findDeletionLeaseToken(objectId)
            );

            assertEquals(
                    1,
                    countDeletionLeases(objectId)
            );

            // No repair lease should have been created.
            assertEquals(
                    0,
                    countActiveRepairLeases(objectId)
            );

        } finally {

            // Always release the deletion transaction.
            allowDeletionCommit.countDown();

            executor.shutdownNow();

            assertTrue(
                    executor.awaitTermination(5, TimeUnit.SECONDS),
                    "Concurrency-test threads must terminate."
            );
        }
    }


    // =========================================================
    // REPAIR CLAIM HELPER
    // =========================================================

    /**
     * Calls the actual transactional repair-claim service.
     *
     * When called inside an existing TransactionTemplate transaction,
     * Spring joins that transaction using the default REQUIRED propagation.
     */
    private Optional<UUID> claimRepair(UUID objectId) {

        return metadataService.claimReplicaRepair(
                objectId,
                CHUNK_NUMBER,
                NODE_2,
                HEALTHY_NODES,
                REPLICATION_FACTOR,
                Instant.now().plus(Duration.ofMinutes(10))
        );
    }


    // =========================================================
    // DATABASE STATE VERIFICATION
    // =========================================================

    private String findObjectStatus(UUID objectId) {

        return jdbcTemplate.queryForObject(
                """
                SELECT status
                FROM objects
                WHERE id = ?
                """,
                String.class,
                objectId
        );
    }


    private UUID findRepairLeaseToken(
            UUID objectId,
            String nodeId
    ) {

        return jdbcTemplate.queryForObject(
                """
                SELECT repair_lease_token
                FROM object_chunk_replicas
                WHERE object_id = ?
                  AND chunk_number = ?
                  AND node_id = ?
                """,
                UUID.class,
                objectId,
                CHUNK_NUMBER,
                nodeId
        );
    }


    private UUID findDeletionLeaseToken(UUID objectId) {

        return jdbcTemplate.queryForObject(
                """
                SELECT deletion_lease_token
                FROM objects
                WHERE id = ?
                """,
                UUID.class,
                objectId
        );
    }


    private int countActiveRepairLeases(UUID objectId) {

        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM object_chunk_replicas
                WHERE object_id = ?
                  AND repair_lease_token IS NOT NULL
                  AND repair_lease_until > CURRENT_TIMESTAMP
                """,
                Integer.class,
                objectId
        );

        return count == null ? 0 : count;
    }


    private int countDeletionLeases(UUID objectId) {

        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM objects
                WHERE id = ?
                  AND deletion_lease_token IS NOT NULL
                  AND deletion_lease_until > CURRENT_TIMESTAMP
                """,
                Integer.class,
                objectId
        );

        return count == null ? 0 : count;
    }


    // =========================================================
    // DATABASE FIXTURE HELPERS
    // =========================================================

    private void insertObject(UUID objectId) {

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
                "deletion-concurrency-test.txt",
                100L,
                "ACTIVE",
                "DISTRIBUTED"
        );
    }


    private void insertChunk(UUID objectId) {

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
                CHUNK_NUMBER,
                100L,
                CHECKSUM
        );
    }


    private void insertReplica(
            UUID objectId,
            String nodeId
    ) {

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
                    ?, ?, ?, ?,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP
                )
                """,
                objectId,
                CHUNK_NUMBER,
                nodeId,
                "AVAILABLE"
        );
    }


    // =========================================================
    // CONCURRENCY HELPER
    // =========================================================

    /**
     * Waits for another transaction to be released.
     *
     * The timeout prevents a failed test from hanging indefinitely.
     */
    private static void awaitLatch(CountDownLatch latch) {

        try {

            if (!latch.await(10, TimeUnit.SECONDS)) {

                throw new IllegalStateException(
                        "Timed out waiting for transaction release."
                );
            }

        } catch (InterruptedException exception) {

            Thread.currentThread().interrupt();

            throw new IllegalStateException(
                    "Transaction thread was interrupted.",
                    exception
            );
        }
    }
}