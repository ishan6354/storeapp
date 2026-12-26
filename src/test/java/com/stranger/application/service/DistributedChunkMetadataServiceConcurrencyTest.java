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