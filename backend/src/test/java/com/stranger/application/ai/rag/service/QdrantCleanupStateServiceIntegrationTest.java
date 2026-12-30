package com.stranger.application.ai.rag.service;

import com.stranger.application.ai.rag.domain.DocumentIndexVersion;
import com.stranger.application.ai.rag.domain.DocumentSourceType;
import com.stranger.application.ai.rag.domain.QdrantCleanupStatus;
import com.stranger.application.ai.rag.repository.DocumentIndexVersionRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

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
import org.springframework.transaction.support.TransactionTemplate;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;


/**
 * PostgreSQL integration tests for durable Qdrant cleanup.
 *
 * Uses the actual StoreApp Liquibase migrations and PostgreSQL 16.
 *
 * Verifies:
 *
 * 1. Pending cleanup can be claimed.
 * 2. Future retries are not claimed prematurely.
 * 3. Active leases cannot be claimed twice.
 * 4. Expired leases can be reclaimed.
 * 5. Stale workers cannot complete another worker's lease.
 * 6. Failed cleanup can be scheduled for retry.
 * 7. Completed cleanup is not claimed again.
 * 8. Concurrent coordinators respect PostgreSQL SKIP LOCKED.
 */
@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(QdrantCleanupStateService.class)
class QdrantCleanupStateServiceIntegrationTest {

    // ============================================================
    // POSTGRESQL TEST CONTAINER
    // ============================================================

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_qdrant_cleanup_test")
                    .withUsername("test")
                    .withPassword("test");


    @DynamicPropertySource
    static void configureDatabase(
            DynamicPropertyRegistry registry
    ) {

        registry.add(
                "spring.datasource.url",
                POSTGRES::getJdbcUrl
        );

        registry.add(
                "spring.datasource.username",
                POSTGRES::getUsername
        );

        registry.add(
                "spring.datasource.password",
                POSTGRES::getPassword
        );

        registry.add(
                "spring.datasource.driver-class-name",
                POSTGRES::getDriverClassName
        );

        registry.add(
                "spring.liquibase.enabled",
                () -> true
        );

        registry.add(
                "spring.liquibase.change-log",
                () -> "classpath:/db/changelog/db.changelog-master.yaml"
        );
    }


    // ============================================================
    // DEPENDENCIES
    // ============================================================

    @Autowired
    private DocumentIndexVersionRepository repository;

    @Autowired
    private QdrantCleanupStateService stateService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private TransactionTemplate transactionTemplate;

    private static final Duration LEASE_DURATION =
            Duration.ofMinutes(2);


    // ============================================================
    // INITIALIZATION
    // ============================================================

    @BeforeEach
    void setUp() {

        // Remove fixtures left by previous test methods.
        cleanupTestFixtures();

        transactionTemplate = new TransactionTemplate(
                transactionManager
        );
    }
    /**
     * Removes only records created by this test class.
     *
     * The test container is shared across test methods, and
     * automatic transaction rollback is disabled.
     *
     * Delete child records before their referenced parent records.
     */
    private void cleanupTestFixtures() {

        jdbcTemplate.update("""
            DELETE FROM document_index_versions
            WHERE owner_id IN (
                SELECT id
                FROM users
                WHERE email LIKE 'qdrant-test-%'
            )
            """);

        jdbcTemplate.update("""
            DELETE FROM ai_jobs
            WHERE owner_id IN (
                SELECT id
                FROM users
                WHERE email LIKE 'qdrant-test-%'
            )
            """);

        jdbcTemplate.update("""
            DELETE FROM objects
            WHERE owner_id IN (
                SELECT id
                FROM users
                WHERE email LIKE 'qdrant-test-%'
            )
            """);

        jdbcTemplate.update("""
            DELETE FROM users
            WHERE email LIKE 'qdrant-test-%'
            """);
    }


    // ============================================================
    // TEST 1: CLAIM PENDING CLEANUP
    // ============================================================

    @Test
    void shouldClaimPendingCleanupAndPersistNewLease() {

        UUID versionId = insertFailedIndexVersion();

        List<QdrantCleanupTask> tasks =
                stateService.claimAvailable(
                        1,
                        LEASE_DURATION
                );

        assertEquals(1, tasks.size());

        QdrantCleanupTask task = tasks.get(0);

        assertEquals(versionId, task.indexVersionId());

        assertEquals(1, task.attemptCount());

        assertNotNull(task.leaseToken());

        DocumentIndexVersion version =
                findVersion(versionId);

        assertEquals(
                QdrantCleanupStatus.IN_PROGRESS,
                version.getQdrantCleanupStatus()
        );

        assertEquals(
                task.leaseToken(),
                version.getQdrantCleanupLeaseToken()
        );

        assertEquals(
                1,
                version.getQdrantCleanupAttemptCount()
        );

        assertTrue(
                version.getQdrantCleanupLeaseUntil()
                        .isAfter(Instant.now())
        );
    }


    // ============================================================
    // TEST 2: DO NOT CLAIM FUTURE RETRIES
    // ============================================================

    @Test
    void shouldNotClaimCleanupBeforeRetryTimestamp() {

        UUID versionId = insertFailedIndexVersion();

        Instant retryAt = Instant.now().plusSeconds(3600);

        jdbcTemplate.update(
                """
                UPDATE document_index_versions
                SET qdrant_cleanup_next_attempt_at = ?
                WHERE id = ?
                """,
                Timestamp.from(retryAt),
                versionId
        );

        List<QdrantCleanupTask> tasks =
                stateService.claimAvailable(
                        10,
                        LEASE_DURATION
                );

        assertTrue(tasks.isEmpty());

        assertEquals(
                QdrantCleanupStatus.PENDING,
                findVersion(versionId).getQdrantCleanupStatus()
        );
    }


    // ============================================================
    // TEST 3: ACTIVE LEASE CANNOT BE CLAIMED TWICE
    // ============================================================

    @Test
    void shouldNotClaimCleanupWithActiveLease() {

        UUID versionId = insertFailedIndexVersion();

        List<QdrantCleanupTask> firstClaim =
                stateService.claimAvailable(
                        1,
                        LEASE_DURATION
                );

        assertEquals(1, firstClaim.size());

        QdrantCleanupTask originalTask = firstClaim.get(0);

        List<QdrantCleanupTask> secondClaim =
                stateService.claimAvailable(
                        10,
                        LEASE_DURATION
                );

        assertTrue(secondClaim.isEmpty());

        assertEquals(
                originalTask.leaseToken(),
                findVersion(versionId).getQdrantCleanupLeaseToken()
        );

        assertEquals(
                1,
                findVersion(versionId).getQdrantCleanupAttemptCount()
        );
    }


    // ============================================================
    // TEST 4: RECLAIM EXPIRED LEASE
    // ============================================================

    @Test
    void shouldReclaimExpiredCleanupLeaseWithNewToken() {

        UUID versionId = insertFailedIndexVersion();

        List<QdrantCleanupTask> firstClaim =
                stateService.claimAvailable(
                        1,
                        LEASE_DURATION
                );

        QdrantCleanupTask originalTask = firstClaim.get(0);

        // Simulate the original worker crashing.
        jdbcTemplate.update(
                """
                UPDATE document_index_versions
                SET qdrant_cleanup_lease_until = ?
                WHERE id = ?
                """,
                Timestamp.from(Instant.now().minusSeconds(10)),
                versionId
        );

        List<QdrantCleanupTask> recoveredClaim =
                stateService.claimAvailable(
                        1,
                        LEASE_DURATION
                );

        assertEquals(1, recoveredClaim.size());

        QdrantCleanupTask recoveredTask = recoveredClaim.get(0);

        assertEquals(versionId, recoveredTask.indexVersionId());

        assertNotEquals(
                originalTask.leaseToken(),
                recoveredTask.leaseToken()
        );

        assertEquals(
                2,
                recoveredTask.attemptCount()
        );

        assertEquals(
                recoveredTask.leaseToken(),
                findVersion(versionId).getQdrantCleanupLeaseToken()
        );
    }


    // ============================================================
    // TEST 5: STALE WORKER CANNOT COMPLETE RECLAIMED TASK
    // ============================================================

    @Test
    void shouldRejectStaleLeaseAndAllowCurrentWorkerToComplete() {

        UUID versionId = insertFailedIndexVersion();

        QdrantCleanupTask originalTask =
                stateService.claimAvailable(
                        1,
                        LEASE_DURATION
                ).get(0);

        // Expire the original worker's lease.
        jdbcTemplate.update(
                """
                UPDATE document_index_versions
                SET qdrant_cleanup_lease_until = ?
                WHERE id = ?
                """,
                Timestamp.from(Instant.now().minusSeconds(10)),
                versionId
        );

        QdrantCleanupTask recoveredTask =
                stateService.claimAvailable(
                        1,
                        LEASE_DURATION
                ).get(0);

        // The original worker must not complete the new worker's task.
        assertFalse(
                stateService.markCompleted(originalTask)
        );

        assertEquals(
                QdrantCleanupStatus.IN_PROGRESS,
                findVersion(versionId).getQdrantCleanupStatus()
        );

        // The new lease owner can complete it.
        assertTrue(
                stateService.markCompleted(recoveredTask)
        );

        DocumentIndexVersion completedVersion =
                findVersion(versionId);

        assertEquals(
                QdrantCleanupStatus.COMPLETED,
                completedVersion.getQdrantCleanupStatus()
        );

        assertNull(completedVersion.getQdrantCleanupLeaseToken());

        assertNull(completedVersion.getQdrantCleanupLeaseUntil());
    }


    // ============================================================
    // TEST 6: FAILED CLEANUP CAN BE RESCHEDULED
    // ============================================================

    @Test
    void shouldPersistCleanupRetryAndReleaseLease() {

        UUID versionId = insertFailedIndexVersion();

        QdrantCleanupTask task =
                stateService.claimAvailable(
                        1,
                        LEASE_DURATION
                ).get(0);

        Duration retryDelay = Duration.ofSeconds(40);

        Instant beforeRetry = Instant.now();

        boolean scheduled = stateService.scheduleRetry(
                task,
                retryDelay,
                "Simulated Qdrant connection failure."
        );

        assertTrue(scheduled);

        DocumentIndexVersion version =
                findVersion(versionId);

        assertEquals(
                QdrantCleanupStatus.PENDING,
                version.getQdrantCleanupStatus()
        );

        assertNull(version.getQdrantCleanupLeaseToken());

        assertNull(version.getQdrantCleanupLeaseUntil());

        assertEquals(
                1,
                version.getQdrantCleanupAttemptCount()
        );

        assertEquals(
                "Simulated Qdrant connection failure.",
                version.getQdrantCleanupError()
        );

        assertTrue(
                version.getQdrantCleanupNextAttemptAt()
                        .isAfter(beforeRetry.plusSeconds(30))
        );

        // The task must not be immediately claimed again.
        assertTrue(
                stateService.claimAvailable(
                        1,
                        LEASE_DURATION
                ).isEmpty()
        );
    }


    // ============================================================
    // TEST 7: COMPLETED CLEANUP IS NEVER CLAIMED AGAIN
    // ============================================================

    @Test
    void shouldNotClaimCompletedCleanupAgain() {

        UUID versionId = insertFailedIndexVersion();

        QdrantCleanupTask task =
                stateService.claimAvailable(
                        1,
                        LEASE_DURATION
                ).get(0);

        assertTrue(stateService.markCompleted(task));

        assertTrue(
                stateService.claimAvailable(
                        10,
                        LEASE_DURATION
                ).isEmpty()
        );

        assertEquals(
                QdrantCleanupStatus.COMPLETED,
                findVersion(versionId).getQdrantCleanupStatus()
        );
    }


    // ============================================================
    // TEST 8: CONCURRENT COORDINATORS AND SKIP LOCKED
    // ============================================================

    @Test
    void shouldAllowSecondCoordinatorToClaimDifferentRow()
            throws Exception {

        UUID firstVersionId = insertFailedIndexVersion();

        UUID secondVersionId = insertFailedIndexVersion();

        CountDownLatch firstCoordinatorLockedRow =
                new CountDownLatch(1);

        CountDownLatch releaseFirstCoordinator =
                new CountDownLatch(1);

        ExecutorService executor =
                Executors.newSingleThreadExecutor();

        try {

            /*
             * Coordinator one:
             *
             * Acquires the first eligible row lock and deliberately
             * keeps the transaction open.
             */
            Future<UUID> firstCoordinator =
                    executor.submit(() ->
                            transactionTemplate.execute(transaction -> {

                                List<DocumentIndexVersion> candidates =
                                        repository.findQdrantCleanupCandidatesForUpdate(
                                                Instant.now(),
                                                1
                                        );

                                assertEquals(1, candidates.size());

                                UUID lockedId =
                                        candidates.get(0).getId();

                                firstCoordinatorLockedRow.countDown();

                                try {

                                    if (!releaseFirstCoordinator.await(
                                            10,
                                            TimeUnit.SECONDS
                                    )) {
                                        throw new IllegalStateException(
                                                "Timed out waiting to release first coordinator."
                                        );
                                    }

                                } catch (InterruptedException exception) {

                                    Thread.currentThread().interrupt();

                                    throw new IllegalStateException(
                                            "Coordinator interrupted.",
                                            exception
                                    );
                                }

                                // Transaction commits only after returning.
                                return lockedId;
                            })
                    );

            assertTrue(
                    firstCoordinatorLockedRow.await(
                            10,
                            TimeUnit.SECONDS
                    ),
                    "First coordinator did not acquire its row lock."
            );

            /*
             * Coordinator two:
             *
             * Attempts to claim a candidate while coordinator one
             * still holds the first row lock.
             *
             * PostgreSQL SKIP LOCKED should return the other row.
             */
            List<QdrantCleanupTask> secondCoordinator =
                    stateService.claimAvailable(
                            1,
                            LEASE_DURATION
                    );

            assertEquals(1, secondCoordinator.size());

            // Allow coordinator one to finish and commit its transaction.
// This releases the PostgreSQL row lock.
            releaseFirstCoordinator.countDown();

            UUID lockedVersionId =
                    firstCoordinator.get(10, TimeUnit.SECONDS);

            UUID secondClaimedId =
                    secondCoordinator.get(0).indexVersionId();

            assertNotEquals(
                    lockedVersionId,
                    secondClaimedId
            );

            assertTrue(
                    List.of(firstVersionId, secondVersionId)
                            .contains(secondClaimedId)
            );

            assertNotNull(
                    findVersion(secondClaimedId)
                            .getQdrantCleanupLeaseToken()
            );

        } finally {

            // Always release the first transaction's lock.
            releaseFirstCoordinator.countDown();

            executor.shutdownNow();
        }
    }


    // ============================================================
    // DATABASE FIXTURES
    // ============================================================

    /**
     * Inserts the parent rows required by document_index_versions.
     *
     * Uses the actual foreign-key relationships:
     *
     * users -> objects
     * users -> ai_jobs
     * users, objects, ai_jobs -> document_index_versions
     */
    private UUID insertFailedIndexVersion() {

        UUID ownerId = insertUser();

        UUID objectId = insertObject(ownerId);

        UUID jobId = insertDocumentIndexingJob(
                ownerId,
                objectId
        );

        DocumentIndexVersion version =
                new DocumentIndexVersion(
                        ownerId,
                        objectId,
                        jobId,
                        "a".repeat(64),
                        DocumentSourceType.DOCUMENT
                );

        // FAILED automatically enters the Qdrant cleanup queue.
        version.markFailed(
                "TEST_CLEANUP",
                "Created by Qdrant cleanup integration test."
        );

        return repository.saveAndFlush(version).getId();
    }


    private UUID insertUser() {

        UUID ownerId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO users (
                    id,
                    email,
                    password_hash,
                    role,
                    enabled
                )
                VALUES (?, ?, ?, 'USER', TRUE)
                """,
                ownerId,
                "qdrant-test-" + UUID.randomUUID() + "@example.test",
                "test-password-hash"
        );

        return ownerId;
    }


    private UUID insertObject(UUID ownerId) {

        UUID objectId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO objects (
                    id,
                    owner_id,
                    original_filename,
                    size_bytes,
                    status,
                    created_at,
                    updated_at,
                    storage_mode
                )
                VALUES (
                    ?, ?, ?, ?,
                    'ACTIVE',
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP,
                    'LOCAL'
                )
                """,
                objectId,
                ownerId,
                "qdrant-cleanup-test.txt",
                128L
        );

        return objectId;
    }


    private UUID insertDocumentIndexingJob(
            UUID ownerId,
            UUID objectId
    ) {

        UUID jobId = UUID.randomUUID();

        Instant now = Instant.now();

        Timestamp timestamp = Timestamp.from(now);

        UUID jobLeaseToken = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO ai_jobs (
                    id,
                    owner_id,
                    job_type,
                    status,
                    input_object_id,
                    request_payload,
                    attempt_count,
                    max_attempts,
                    available_at,
                    created_at,
                    updated_at,
                    started_at,
                    lease_token,
                    lease_expires_at
                )
                VALUES (
                    ?, ?,
                    'DOCUMENT_INDEXING',
                    'RUNNING',
                    ?,
                    '{}',
                    1,
                    3,
                    ?, ?, ?, ?,
                    ?,
                    ?
                )
                """,
                jobId,
                ownerId,
                objectId,
                timestamp,
                timestamp,
                timestamp,
                timestamp,
                jobLeaseToken,
                Timestamp.from(now.plusSeconds(300))
        );

        return jobId;
    }


    // ============================================================
    // DATABASE READ HELPERS
    // ============================================================

    private DocumentIndexVersion findVersion(UUID versionId) {

        return repository.findById(versionId)
                .orElseThrow(() ->
                        new AssertionError(
                                "Document index version not found: "
                                        + versionId
                        )
                );
    }
}