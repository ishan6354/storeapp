package com.stranger.application.service;

import com.stranger.application.repository.StoredObjectRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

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

import static org.junit.jupiter.api.Assertions.*;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers

// Import the actual metadata service rather than mocking it.
@Import(DistributedChunkMetadataService.class)

// Disable the test-level transaction.
// Each service invocation must execute in its own transaction.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DistributedChunkMetadataServiceConcurrencyTest {

    // Start an isolated PostgreSQL database for this integration test.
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

    // All three configured storage nodes are healthy in this test.
    private static final Set<String> HEALTHY_NODES =
            Set.of(NODE_1, NODE_2, NODE_3);

    // For this concurrency scenario, Node 1 is the only preferred node.
    // Nodes 2 and 3 are excess replicas.
    private static final Set<String> PREFERRED_NODES =
            Set.of(NODE_1);

    // This test uses RF=1 so two different excess replicas can compete.
    private static final int REPLICATION_FACTOR = 1;

    private static final String CHECKSUM =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    @Autowired
    private DistributedChunkMetadataService metadataService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    // Configure PostgreSQL and the test-specific replication factor.
    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {

        // Connect Spring Boot to the temporary PostgreSQL container.
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        registry.add(
                "spring.datasource.driver-class-name",
                POSTGRES::getDriverClassName
        );

        // Use the real Liquibase migrations.
        registry.add("spring.liquibase.enabled", () -> true);

        registry.add(
                "spring.liquibase.change-log",
                () -> "classpath:/db/changelog/db.changelog-master.yaml"
        );

        // Override only the replication factor.
        // The three storage nodes continue to come from application.yaml.
        registry.add(
                "storeapp.replication-factor",
                () -> REPLICATION_FACTOR
        );
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void concurrentCleanupClaims_shouldAllowOnlyOneWorkerPerChunk()
            throws Exception {

        // -----------------------------------------------------
        // 1. Arrange the database records.
        // -----------------------------------------------------

        // Create a unique object for this test execution.
        UUID objectId = UUID.randomUUID();

        // Insert an ACTIVE distributed object.
        insertObject(objectId);

        // Create its first logical chunk.
        insertChunk(objectId, 1);

        // Node 1 is preferred.
        insertReplica(objectId, 1, NODE_1);

        // Nodes 2 and 3 are excess replicas.
        // Two workers will compete to clean these copies.
        insertReplica(objectId, 1, NODE_2);
        insertReplica(objectId, 1, NODE_3);

        // -----------------------------------------------------
        // 2. Prepare two competing cleanup workers.
        // -----------------------------------------------------

        // Both workers signal readiness before starting.
        CountDownLatch ready = new CountDownLatch(2);

        // Neither worker starts until this latch is released.
        CountDownLatch start = new CountDownLatch(1);

        // Use two separate threads to create concurrent transactions.
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {

            // Worker 1 attempts to clean Node 2.
            Future<Optional<UUID>> worker1 = executor.submit(() ->
                    attemptCleanup(
                            objectId,
                            NODE_2,
                            ready,
                            start
                    )
            );

            // Worker 2 attempts to clean Node 3.
            Future<Optional<UUID>> worker2 = executor.submit(() ->
                    attemptCleanup(
                            objectId,
                            NODE_3,
                            ready,
                            start
                    )
            );

            // Wait until both workers are ready.
            assertTrue(
                    ready.await(10, TimeUnit.SECONDS),
                    "Both cleanup workers should become ready."
            );

            // Release both workers at approximately the same time.
            start.countDown();

            // Wait for both database transactions to complete.
            Optional<UUID> result1 = worker1.get(20, TimeUnit.SECONDS);
            Optional<UUID> result2 = worker2.get(20, TimeUnit.SECONDS);

            // -------------------------------------------------
            // 3. Verify that exactly one worker acquired a lease.
            // -------------------------------------------------

            int successfulClaims =
                    (result1.isPresent() ? 1 : 0)
                            + (result2.isPresent() ? 1 : 0);

            assertEquals(
                    1,
                    successfulClaims,
                    "Only one excess-replica cleanup should be claimed per chunk."
            );

            // Identify the worker that successfully claimed cleanup.
            String winningNode = result1.isPresent() ? NODE_2 : NODE_3;

            UUID winningToken = result1.orElseGet(
                    () -> result2.orElseThrow()
            );

            // -------------------------------------------------
            // 4. Verify the actual PostgreSQL cleanup leases.
            // -------------------------------------------------

            // Count all active cleanup leases for this logical chunk.
            Integer activeLeaseCount = jdbcTemplate.queryForObject(
                    """
                    SELECT COUNT(*)
                    FROM object_chunk_replicas
                    WHERE object_id = ?
                      AND chunk_number = 1
                      AND cleanup_lease_token IS NOT NULL
                      AND cleanup_lease_until > CURRENT_TIMESTAMP
                    """,
                    Integer.class,
                    objectId
            );

            assertNotNull(activeLeaseCount);

            assertEquals(
                    1,
                    activeLeaseCount,
                    "PostgreSQL must contain exactly one active cleanup lease."
            );

            // Read the winning worker's cleanup token from PostgreSQL.
            UUID storedToken = jdbcTemplate.queryForObject(
                    """
                    SELECT cleanup_lease_token
                    FROM object_chunk_replicas
                    WHERE object_id = ?
                      AND chunk_number = 1
                      AND node_id = ?
                    """,
                    UUID.class,
                    objectId,
                    winningNode
            );

            // Verify that the database contains the correct ownership token.
            assertEquals(winningToken, storedToken);

            System.out.println(
                    "Concurrent cleanup test passed. Winning node: "
                            + winningNode
            );

        } finally {

            // Ensure waiting workers are released, even when an assertion fails.
            start.countDown();

            // Shut down both worker threads.
            executor.shutdownNow();

            // Wait for executor termination.
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void concurrentCorruptCleanupClaims_shouldAllowOnlyOneWorkerToOwnTarget()
            throws Exception {

        // ---------------------------------------------------------
        // 1. PREPARE AN ISOLATED DATABASE SCENARIO
        // ---------------------------------------------------------

        UUID objectId = UUID.randomUUID();
        UUID verificationToken = UUID.randomUUID();

        insertObject(objectId);
        insertChunk(objectId, 1);

        Instant now = Instant.now();

        // Node 1 contains the independently verified alternate.
        insertCorruptCleanupReplica(
                objectId,
                NODE_1,
                "AVAILABLE",
                verificationToken,
                now.plus(Duration.ofMinutes(15)),
                now.minusSeconds(30),
                now.minusSeconds(10)
        );

        // Node 2 contains the corrupt replica that both workers target.
        insertCorruptCleanupReplica(
                objectId,
                NODE_2,
                "CORRUPT",
                null,
                null,
                null,
                null
        );

        // ---------------------------------------------------------
        // 2. PREPARE TWO INDEPENDENT TRANSACTIONS
        // ---------------------------------------------------------

        CountDownLatch firstClaimAcquired = new CountDownLatch(1);

        // Keeps the first transaction open after acquiring its lease.
        CountDownLatch releaseFirstTransaction = new CountDownLatch(1);

        CountDownLatch secondAttemptStarted = new CountDownLatch(1);

        AtomicReference<UUID> firstCleanupToken = new AtomicReference<>();

        AtomicInteger firstBackendPid = new AtomicInteger();
        AtomicInteger secondBackendPid = new AtomicInteger();

        ExecutorService executor = Executors.newFixedThreadPool(2);

        TransactionTemplate transactions =
                new TransactionTemplate(transactionManager);

        try {

            // -----------------------------------------------------
            // 3. WORKER 1 CLAIMS CLEANUP AND HOLDS THE TRANSACTION
            // -----------------------------------------------------

            Future<Optional<UUID>> firstWorker = executor.submit(() ->
                    transactions.execute(transaction -> {

                        Optional<UUID> result =
                                metadataService.claimCorruptReplicaCleanup(
                                        objectId,
                                        1,
                                        NODE_2,
                                        NODE_1,
                                        verificationToken,
                                        Instant.now().plus(Duration.ofMinutes(10))
                                );

                        result.ifPresent(firstCleanupToken::set);

                        firstBackendPid.set(
                                jdbcTemplate.queryForObject(
                                        "SELECT pg_backend_pid()",
                                        Integer.class
                                )
                        );

                        // Notify the main thread that the claim is complete.
                        firstClaimAcquired.countDown();

                        /*
                         * Keep the transaction open.
                         *
                         * The PostgreSQL object and replica locks remain
                         * held until this transaction commits.
                         */
                        awaitCorruptCleanupLatch(releaseFirstTransaction);

                        return result;
                    })
            );

            assertTrue(
                    firstClaimAcquired.await(10, TimeUnit.SECONDS),
                    "First worker should acquire its cleanup claim."
            );

            assertNotNull(
                    firstCleanupToken.get(),
                    "First worker must obtain a cleanup lease."
            );

            // -----------------------------------------------------
            // 4. WORKER 2 ATTEMPTS THE SAME CLEANUP CLAIM
            // -----------------------------------------------------

            Future<Optional<UUID>> secondWorker = executor.submit(() ->
                    transactions.execute(transaction -> {

                        secondBackendPid.set(
                                jdbcTemplate.queryForObject(
                                        "SELECT pg_backend_pid()",
                                        Integer.class
                                )
                        );

                        secondAttemptStarted.countDown();

                        return metadataService.claimCorruptReplicaCleanup(
                                objectId,
                                1,
                                NODE_2,
                                NODE_1,
                                verificationToken,
                                Instant.now().plus(Duration.ofMinutes(10))
                        );
                    })
            );

            assertTrue(
                    secondAttemptStarted.await(10, TimeUnit.SECONDS),
                    "Second worker should start its transaction."
            );

            // -----------------------------------------------------
            // 5. VERIFY ACTUAL POSTGRESQL LOCK CONTENTION
            // -----------------------------------------------------

            assertTrue(
                    awaitCorruptCleanupDatabaseBlock(
                            secondBackendPid.get(),
                            firstBackendPid.get()
                    ),
                    "Second transaction should wait for the first transaction's object lock."
            );

            // -----------------------------------------------------
            // 6. RELEASE THE FIRST TRANSACTION
            // -----------------------------------------------------

            releaseFirstTransaction.countDown();

            Optional<UUID> firstResult =
                    firstWorker.get(10, TimeUnit.SECONDS);

            Optional<UUID> secondResult =
                    secondWorker.get(10, TimeUnit.SECONDS);

            // -----------------------------------------------------
            // 7. VERIFY EXCLUSIVE CLEANUP OWNERSHIP
            // -----------------------------------------------------

            assertTrue(
                    firstResult.isPresent(),
                    "First worker should successfully claim cleanup."
            );

            assertTrue(
                    secondResult.isEmpty(),
                    "Second worker must not acquire another cleanup lease."
            );

            Integer activeCleanupLeases = jdbcTemplate.queryForObject(
                    """
                    SELECT COUNT(*)
                    FROM object_chunk_replicas
                    WHERE object_id = ?
                      AND chunk_number = 1
                      AND cleanup_lease_token IS NOT NULL
                      AND cleanup_lease_until > CURRENT_TIMESTAMP
                    """,
                    Integer.class,
                    objectId
            );

            assertEquals(
                    1,
                    activeCleanupLeases,
                    "Exactly one active cleanup lease should exist."
            );

            UUID storedCleanupToken = jdbcTemplate.queryForObject(
                    """
                    SELECT cleanup_lease_token
                    FROM object_chunk_replicas
                    WHERE object_id = ?
                      AND chunk_number = 1
                      AND node_id = ?
                    """,
                    UUID.class,
                    objectId,
                    NODE_2
            );

            assertEquals(
                    firstResult.orElseThrow(),
                    storedCleanupToken,
                    "PostgreSQL must preserve the first worker's ownership token."
            );

            // The independently verified alternate must remain unchanged.
            UUID storedVerificationToken = jdbcTemplate.queryForObject(
                    """
                    SELECT verification_lease_token
                    FROM object_chunk_replicas
                    WHERE object_id = ?
                      AND chunk_number = 1
                      AND node_id = ?
                    """,
                    UUID.class,
                    objectId,
                    NODE_1
            );

            assertEquals(verificationToken, storedVerificationToken);

            assertEquals(
                    "AVAILABLE",
                    findReplicaStatus(objectId, NODE_1)
            );

            assertEquals(
                    "CORRUPT",
                    findReplicaStatus(objectId, NODE_2)
            );

            System.out.println(
                    "Corrupt cleanup contention passed. "
                            + "Exactly one transaction acquired the cleanup lease."
            );

        } finally {

            // Never leave the first transaction waiting.
            releaseFirstTransaction.countDown();

            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private void insertCorruptCleanupReplica(
            UUID objectId,
            String nodeId,
            String status,
            UUID verificationToken,
            Instant verificationUntil,
            Instant lastAttemptAt,
            Instant lastVerifiedAt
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
                    ?, 1, ?, ?,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP,
                    ?, ?, ?, ?,
                    NULL, NULL,
                    NULL, NULL
                )
                """,
                objectId,
                nodeId,
                status,
                verificationToken,
                timestampForCorruptCleanupTest(verificationUntil),
                timestampForCorruptCleanupTest(lastAttemptAt),
                timestampForCorruptCleanupTest(lastVerifiedAt)
        );
    }


    private Timestamp timestampForCorruptCleanupTest(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }


    private String findReplicaStatus(UUID objectId, String nodeId) {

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


    private void awaitCorruptCleanupLatch(CountDownLatch latch) {

        try {
            if (!latch.await(15, TimeUnit.SECONDS)) {
                throw new IllegalStateException(
                        "Timed out waiting to release the first transaction."
                );
            }
        } catch (InterruptedException exception) {

            Thread.currentThread().interrupt();

            throw new IllegalStateException(
                    "Interrupted while waiting for transaction release.",
                    exception
            );
        }
    }


    private boolean awaitCorruptCleanupDatabaseBlock(
            int waitingPid,
            int blockingPid
    ) throws InterruptedException {

        long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(10);

        while (System.nanoTime() < deadline) {

            Integer blocked = jdbcTemplate.queryForObject(
                    """
                    SELECT COUNT(*)
                    FROM pg_stat_activity
                    WHERE pid = ?
                      AND wait_event_type = 'Lock'
                      AND CAST(? AS integer) = ANY(pg_blocking_pids(pid))
                    """,
                    Integer.class,
                    waitingPid,
                    blockingPid
            );

            if (blocked != null && blocked > 0) {
                return true;
            }

            Thread.sleep(25);
        }

        return false;
    }

    // ---------------------------------------------------------
    // Executes one real cleanup claim in its own transaction.
    // ---------------------------------------------------------

    private Optional<UUID> attemptCleanup(
            UUID objectId,
            String nodeId,
            CountDownLatch ready,
            CountDownLatch start
    ) throws InterruptedException {

        // Tell the main test thread that this worker is ready.
        ready.countDown();

        // Wait until both workers can start together.
        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException(
                    "Timed out waiting for concurrent test start."
            );
        }

        // Call the actual transactional metadata service.
        return metadataService.claimExcessReplicaCleanup(
                objectId,
                1,
                nodeId,
                HEALTHY_NODES,
                PREFERRED_NODES,
                REPLICATION_FACTOR,
                Instant.now().plus(Duration.ofMinutes(10))
        );
    }

    // ---------------------------------------------------------
    // PostgreSQL fixture methods.
    // ---------------------------------------------------------

    private void insertObject(UUID objectId) {

        // Insert the parent object required by the metadata service.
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
                "concurrency-test.txt",
                100L,
                "ACTIVE",
                "DISTRIBUTED"
        );
    }

    private void insertChunk(UUID objectId, int chunkNumber) {

        // Insert the logical chunk referenced by the replica records.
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
                chunkNumber,
                100L,
                CHECKSUM
        );
    }

    private void insertReplica(
            UUID objectId,
            int chunkNumber,
            String nodeId
    ) {

        // Insert an AVAILABLE physical replica.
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
                chunkNumber,
                nodeId,
                "AVAILABLE"
        );
    }
}