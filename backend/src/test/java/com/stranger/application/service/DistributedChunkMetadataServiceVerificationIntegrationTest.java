package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;

import com.stranger.application.repository.ObjectChunkRepository;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadSessionRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;

import org.springframework.context.ApplicationEventPublisher;

import org.springframework.jdbc.core.JdbcTemplate;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Instant;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
class DistributedChunkMetadataServiceVerificationIntegrationTest {

    private static final String NODE_ID = "storage-node-1";

    private static final int CHUNK_NUMBER = 1;

    private static final String CHECKSUM =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";


    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");


    @DynamicPropertySource
    static void configureDatabase(
            DynamicPropertyRegistry registry
    ) {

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


    @Autowired
    private ObjectChunkRepository chunkRepository;

    @Autowired
    private ObjectChunkReplicaRepository replicaRepository;

    @Autowired
    private StoredObjectRepository objectRepository;

    @Autowired
    private UploadSessionRepository uploadSessionRepository;

    @Autowired
    private ApplicationEventPublisher eventPublisher;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;


    private DistributedChunkMetadataService metadataService;

    private TransactionTemplate transactionTemplate;


    @BeforeEach
    void setUp() {

        StorageNodeProperties nodeProperties =
                new StorageNodeProperties(
                        List.of(
                                new StorageNodeProperties.Node(
                                        NODE_ID,
                                        "http://localhost:8081"
                                )
                        ),
                        1
                );

        // Use the actual production metadata service and repositories.
        metadataService = new DistributedChunkMetadataService(
                chunkRepository,
                replicaRepository,
                eventPublisher,
                nodeProperties,
                objectRepository,
                uploadSessionRepository
        );

        // Manually constructed service instances do not receive @Value.
        ReflectionTestUtils.setField(
                metadataService,
                "verificationLeaseMinutes",
                30L
        );

        transactionTemplate =
                new TransactionTemplate(transactionManager);
    }


    // ============================================================
    // TEST 1: TWO COORDINATORS CANNOT CLAIM THE SAME REPLICA
    // ============================================================

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void shouldAllowOnlyOneConcurrentVerificationClaim()
            throws Exception {

        UUID objectId = createAvailableReplica();

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        ExecutorService executor =
                Executors.newFixedThreadPool(2);

        try {

            Future<Optional<UUID>> coordinatorA =
                    executor.submit(() -> {

                        ready.countDown();

                        if (!start.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException(
                                    "Coordinator A did not receive the start signal."
                            );
                        }

                        return executeInTransaction(() ->
                                metadataService.beginReplicaVerification(
                                        objectId,
                                        CHUNK_NUMBER,
                                        NODE_ID
                                )
                        );
                    });


            Future<Optional<UUID>> coordinatorB =
                    executor.submit(() -> {

                        ready.countDown();

                        if (!start.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException(
                                    "Coordinator B did not receive the start signal."
                            );
                        }

                        return executeInTransaction(() ->
                                metadataService.beginReplicaVerification(
                                        objectId,
                                        CHUNK_NUMBER,
                                        NODE_ID
                                )
                        );
                    });


            assertTrue(
                    ready.await(5, TimeUnit.SECONDS),
                    "Both coordinators must be ready."
            );

            // Both coordinators attempt admission concurrently.
            start.countDown();

            Optional<UUID> resultA =
                    coordinatorA.get(10, TimeUnit.SECONDS);

            Optional<UUID> resultB =
                    coordinatorB.get(10, TimeUnit.SECONDS);


            int successfulClaims =
                    (resultA.isPresent() ? 1 : 0)
                            + (resultB.isPresent() ? 1 : 0);

            assertEquals(
                    1,
                    successfulClaims,
                    "Exactly one coordinator must obtain the lease."
            );

            // The two results must never both contain a token.
            assertFalse(
                    resultA.isPresent() && resultB.isPresent()
            );

        } finally {

            executor.shutdownNow();

            assertTrue(
                    executor.awaitTermination(5, TimeUnit.SECONDS),
                    "Coordinator test threads did not terminate."
            );
        }
    }


    // ============================================================
    // TEST 2: EXPIRED LEASE RECOVERY AND STALE OWNER FENCING
    // ============================================================

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void shouldRecoverExpiredLeaseAndRejectPreviousOwner() {

        UUID objectId = createAvailableReplica();

        // Coordinator A acquires the original verification lease.
        UUID oldToken = executeInTransaction(() ->
                metadataService.beginReplicaVerification(
                        objectId,
                        CHUNK_NUMBER,
                        NODE_ID
                ).orElseThrow()
        );

        // Simulate coordinator A crashing and its lease expiring.
        expireVerificationLease(objectId, oldToken);


        // An expired owner must not be allowed to renew its lease.
        boolean oldRenewal = executeInTransaction(() ->
                metadataService.renewReplicaVerificationLease(
                        objectId,
                        CHUNK_NUMBER,
                        NODE_ID,
                        oldToken
                )
        );

        assertFalse(oldRenewal);


        // Coordinator B takes ownership after expiration.
        UUID newToken = executeInTransaction(() ->
                metadataService.beginReplicaVerification(
                        objectId,
                        CHUNK_NUMBER,
                        NODE_ID
                ).orElseThrow()
        );

        assertNotEquals(oldToken, newToken);


        // Coordinator A cannot release coordinator B's lease.
        boolean oldRelease = executeInTransaction(() ->
                metadataService.releaseReplicaVerification(
                        objectId,
                        CHUNK_NUMBER,
                        NODE_ID,
                        oldToken
                )
        );

        assertFalse(oldRelease);


        // Coordinator A cannot record a stale verification result.
        boolean oldVerification = executeInTransaction(() ->
                metadataService.markReplicaVerified(
                        objectId,
                        CHUNK_NUMBER,
                        NODE_ID,
                        oldToken
                )
        );

        assertFalse(oldVerification);


        // Verify that coordinator B still owns the database lease.
        UUID persistedToken = jdbcTemplate.queryForObject(
                """
                SELECT verification_lease_token
                FROM object_chunk_replicas
                WHERE object_id = ?
                  AND chunk_number = ?
                  AND node_id = ?
                """,
                UUID.class,
                objectId,
                CHUNK_NUMBER,
                NODE_ID
        );

        assertEquals(newToken, persistedToken);


        // The new owner can renew successfully.
        boolean newRenewal = executeInTransaction(() ->
                metadataService.renewReplicaVerificationLease(
                        objectId,
                        CHUNK_NUMBER,
                        NODE_ID,
                        newToken
                )
        );

        assertTrue(newRenewal);


        // The new owner can successfully finalize verification.
        boolean newVerification = executeInTransaction(() ->
                metadataService.markReplicaVerified(
                        objectId,
                        CHUNK_NUMBER,
                        NODE_ID,
                        newToken
                )
        );

        assertTrue(newVerification);
    }


    // ============================================================
    // TRANSACTION HELPER
    // ============================================================

    private <T> T executeInTransaction(Supplier<T> operation) {

        return transactionTemplate.execute(
                status -> operation.get()
        );
    }


    // ============================================================
    // DATABASE FIXTURE HELPERS
    // ============================================================

    private UUID createAvailableReplica() {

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
                    ?, ?, ?, 'ACTIVE',
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP,
                    'DISTRIBUTED'
                )
                """,
                objectId,
                "verification-integration-test.bin",
                100L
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
                CHUNK_NUMBER,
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
                    ?, ?, ?, 'AVAILABLE',
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP
                )
                """,
                objectId,
                CHUNK_NUMBER,
                NODE_ID
        );

        return objectId;
    }


    private void expireVerificationLease(
            UUID objectId,
            UUID leaseToken
    ) {

        jdbcTemplate.update(
                """
                UPDATE object_chunk_replicas

                SET verification_lease_until =
                        CURRENT_TIMESTAMP - INTERVAL '1 minute'

                WHERE object_id = ?
                  AND chunk_number = ?
                  AND node_id = ?
                  AND verification_lease_token = ?
                """,
                objectId,
                CHUNK_NUMBER,
                NODE_ID,
                leaseToken
        );
    }
}