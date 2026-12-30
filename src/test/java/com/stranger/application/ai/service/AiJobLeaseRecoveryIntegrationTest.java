package com.stranger.application.ai.service;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.ai.domain.AiJobType;

import com.stranger.application.ai.rag.client.RagClient;
import com.stranger.application.ai.rag.domain.DocumentIndexStatus;
import com.stranger.application.ai.rag.domain.DocumentIndexVersion;
import com.stranger.application.ai.rag.domain.DocumentSourceType;
import com.stranger.application.ai.rag.domain.QdrantCleanupStatus;
import com.stranger.application.ai.repository.AiJobRepository;
import com.stranger.application.authentication.repository.UserRepository;
import com.stranger.application.domain.StoredObject;

import com.stranger.application.ai.validation.DocumentIndexingValidator;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.ai.rag.repository.DocumentIndexVersionRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.ApplicationEventPublisher;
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

import java.time.Instant;

import java.util.List;
import java.util.UUID;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;


/**
 * PostgreSQL integration tests for AI job lease recovery.
 *
 * Uses the actual StoreApp Liquibase migrations and PostgreSQL 16.
 *
 * Tests:
 *
 * 1. Recover expired jobs when attempts remain.
 * 2. Keep exhausted jobs permanently FAILED.
 * 3. Ignore jobs with active leases.
 * 4. Ignore cancelled and completed jobs.
 * 5. Recover RUNNING jobs without leases.
 * 6. Prevent concurrent recovery workers from processing
 *    the same job.
 *
 * These tests verify actual database locking behavior.
 */
@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AiJobLeaseRecoveryIntegrationTest {

    // ============================================================
    // POSTGRESQL TEST CONTAINER
    // ============================================================

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_recovery_test")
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

        // Apply the actual StoreApp database migrations.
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
    private AiJobRepository aiJobRepository;

    @Autowired
    private StoredObjectRepository storedObjectRepository;

    @Autowired
    private DocumentIndexVersionRepository documentIndexVersionRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private UserRepository userRepository;

    private AiJobService aiJobService;

    private TransactionTemplate transactionTemplate;


    // ============================================================
    // TEST INITIALIZATION
    // ============================================================

    @BeforeEach
    void setUp() {

        /*
         * Remove test data left by previous test executions.
         *
         * Delete in foreign-key dependency order:
         *
         * 1. Document manifests reference AI jobs and objects.
         * 2. AI jobs reference users.
         * 3. Objects reference users.
         * 4. Users can now be removed safely.
         *
         * Only records created by this integration test are affected.
         */
        jdbcTemplate.update("""
        DELETE FROM document_index_versions
        WHERE owner_id IN (
            SELECT id
            FROM users
            WHERE email LIKE 'recovery-test-%@example.test'
        )
        """);

        jdbcTemplate.update("""
        DELETE FROM ai_jobs
        WHERE owner_id IN (
            SELECT id
            FROM users
            WHERE email LIKE 'recovery-test-%@example.test'
        )
        """);

        jdbcTemplate.update("""
        DELETE FROM objects
        WHERE owner_id IN (
            SELECT id
            FROM users
            WHERE email LIKE 'recovery-test-%@example.test'
        )
        """);

        jdbcTemplate.update("""
        DELETE FROM users
        WHERE email LIKE 'recovery-test-%@example.test'
        """);

        /*
         * Use real PostgreSQL repositories for all lifecycle
         * records involved in recovery.
         *
         * Only event publication remains mocked.
         */
        aiJobService = new AiJobService(
                aiJobRepository,
                storedObjectRepository,
                documentIndexVersionRepository,
                mock(ApplicationEventPublisher.class),
                new DocumentIndexingValidator(),
                userRepository,
                configuredRagClient()
        );

        // Allows tests to create independent database transactions.
        transactionTemplate = new TransactionTemplate(
                transactionManager
        );
    }


    // ============================================================
    // TEST 1: RECOVER EXPIRED JOB WITH ATTEMPTS REMAINING
    // ============================================================

    @Test
    void shouldRecoverExpiredJobAndScheduleRetry() {

        // Arrange.
        UUID ownerId = insertUser();

        UUID leaseToken = UUID.randomUUID();

        Instant createdAt = Instant.now().minusSeconds(120);

        Instant expiredAt = Instant.now().minusSeconds(30);

        UUID jobId = insertRunningJob(
                ownerId,
                leaseToken,
                expiredAt,
                createdAt,
                1,
                3
        );

        // Act.
        int recoveredCount = transactionTemplate.execute(
                transaction ->
                        aiJobService.recoverExpiredRunningJobs(10)
        );

        // Assert.
        assertEquals(1, recoveredCount);

        AiJob recoveredJob = findJob(jobId);

        // The abandoned attempt should be recorded.
        assertEquals(
                AiJobStatus.QUEUED,
                recoveredJob.getStatus()
        );

        assertEquals(1, recoveredJob.getAttemptCount());

        assertEquals(
                "AI_WORKER_LEASE_EXPIRED",
                recoveredJob.getErrorCode()
        );

        assertNotNull(recoveredJob.getErrorMessage());

        // A new worker must receive a new lease when it claims the job.
        assertNull(recoveredJob.getLeaseToken());
        assertNull(recoveredJob.getLeaseExpiresAt());

        // The retry should become available approximately five seconds later.
        assertTrue(
                recoveredJob.getAvailableAt().isAfter(
                        Instant.now().minusSeconds(1)
                )
        );

        assertTrue(
                recoveredJob.getAvailableAt().isBefore(
                        Instant.now().plusSeconds(10)
                )
        );
    }


    // ============================================================
    // TEST 2: EXHAUSTED JOB REMAINS FAILED
    // ============================================================

    @Test
    void shouldKeepExpiredJobFailedWhenAttemptsAreExhausted() {

        // Arrange.
        UUID ownerId = insertUser();

        UUID jobId = insertRunningJob(
                ownerId,
                UUID.randomUUID(),
                Instant.now().minusSeconds(30),
                Instant.now().minusSeconds(120),
                3,
                3
        );

        // Act.
        int recoveredCount = transactionTemplate.execute(
                transaction ->
                        aiJobService.recoverExpiredRunningJobs(10)
        );

        // Assert.
        assertEquals(1, recoveredCount);

        AiJob recoveredJob = findJob(jobId);

        assertEquals(
                AiJobStatus.FAILED,
                recoveredJob.getStatus()
        );

        assertEquals(3, recoveredJob.getAttemptCount());

        assertEquals(
                "AI_WORKER_LEASE_EXPIRED",
                recoveredJob.getErrorCode()
        );

        assertNull(recoveredJob.getLeaseToken());

        assertNull(recoveredJob.getLeaseExpiresAt());
    }


    // ============================================================
    // TEST 3: ACTIVE LEASE MUST NOT BE RECOVERED
    // ============================================================

    @Test
    void shouldNotRecoverJobWithActiveLease() {

        // Arrange.
        UUID ownerId = insertUser();

        UUID jobId = insertRunningJob(
                ownerId,
                UUID.randomUUID(),
                Instant.now().plusSeconds(300),
                Instant.now().minusSeconds(60),
                1,
                3
        );

        // Act.
        int recoveredCount = transactionTemplate.execute(
                transaction ->
                        aiJobService.recoverExpiredRunningJobs(10)
        );

        // Assert.
        assertEquals(0, recoveredCount);

        AiJob job = findJob(jobId);

        assertEquals(
                AiJobStatus.RUNNING,
                job.getStatus()
        );

        assertEquals(1, job.getAttemptCount());

        assertNotNull(job.getLeaseToken());

        assertTrue(
                job.getLeaseExpiresAt().isAfter(Instant.now())
        );
    }

    // ============================================================
// CANCELLATION RECOVERY TESTS
// ============================================================

    @Test
    void shouldRecoverExpiredCancellationAndClearLease() {

        UUID ownerId = insertUser();
        UUID leaseToken = UUID.randomUUID();

        Instant now = Instant.now();

        UUID jobId = insertRunningJob(
                ownerId,
                leaseToken,
                now.minusSeconds(30),
                now.minusSeconds(120),
                1,
                3
        );

        // Convert the expired RUNNING job into CANCELLING.
        jdbcTemplate.update(
                "UPDATE ai_jobs SET status = ? WHERE id = ?",
                AiJobStatus.CANCELLING.name(),
                jobId
        );

        int recoveredCount = transactionTemplate.execute(
                transaction ->
                        aiJobService.recoverExpiredCancellations(10)
        );

        assertEquals(1, recoveredCount);

        AiJob recoveredJob = findJob(jobId);

        assertEquals(
                AiJobStatus.CANCELLED,
                recoveredJob.getStatus()
        );

        assertNotNull(recoveredJob.getCancelledAt());

        assertNull(recoveredJob.getLeaseToken());

        assertNull(recoveredJob.getLeaseExpiresAt());
    }

    @Test
    void shouldNotRecoverCancellationWithActiveLease() {

        UUID ownerId = insertUser();
        UUID leaseToken = UUID.randomUUID();

        Instant now = Instant.now();

        UUID jobId = insertRunningJob(
                ownerId,
                leaseToken,
                now.plusSeconds(120),
                now.minusSeconds(120),
                1,
                3
        );

        jdbcTemplate.update(
                "UPDATE ai_jobs SET status = ? WHERE id = ?",
                AiJobStatus.CANCELLING.name(),
                jobId
        );

        int recoveredCount = transactionTemplate.execute(
                transaction ->
                        aiJobService.recoverExpiredCancellations(10)
        );

        assertEquals(0, recoveredCount);

        AiJob job = findJob(jobId);

        assertEquals(
                AiJobStatus.CANCELLING,
                job.getStatus()
        );

        assertEquals(leaseToken, job.getLeaseToken());

        assertTrue(job.getLeaseExpiresAt().isAfter(Instant.now()));
    }

    @Test
    void shouldNotRecoverExpiredRunningJobAsCancellation() {

        UUID ownerId = insertUser();
        UUID leaseToken = UUID.randomUUID();

        Instant now = Instant.now();

        UUID jobId = insertRunningJob(
                ownerId,
                leaseToken,
                now.minusSeconds(30),
                now.minusSeconds(120),
                1,
                3
        );

        int recoveredCount = transactionTemplate.execute(
                transaction ->
                        aiJobService.recoverExpiredCancellations(10)
        );

        assertEquals(0, recoveredCount);

        AiJob job = findJob(jobId);

        assertEquals(
                AiJobStatus.RUNNING,
                job.getStatus()
        );

        assertEquals(leaseToken, job.getLeaseToken());
    }


    // ============================================================
    // RAG MANIFEST TERMINAL TRANSITION INTEGRATION TESTS
    // ============================================================

    @Test
    void shouldKeepRagManifestIndexingWhenExpiredJobIsRetried() {

        UUID ownerId = insertUser();
        UUID objectId = insertActiveObject(ownerId);

        UUID jobId = insertRunningDocumentIndexingJob(
                ownerId,
                objectId,
                UUID.randomUUID(),
                Instant.now().minusSeconds(30),
                Instant.now().minusSeconds(120),
                1,
                3
        );

        insertRagManifest(ownerId, objectId, jobId);

        int recoveredCount = transactionTemplate.execute(
                transaction ->
                        aiJobService.recoverExpiredRunningJobs(10)
        );

        assertEquals(1, recoveredCount);

        AiJob recoveredJob = findJob(jobId);

        assertEquals(
                AiJobStatus.QUEUED,
                recoveredJob.getStatus()
        );

        DocumentIndexVersion manifest = findManifest(jobId);

        assertEquals(
                DocumentIndexStatus.INDEXING,
                manifest.getStatus(),
                "A retryable job failure must not terminate its manifest."
        );

        assertEquals(
                QdrantCleanupStatus.NOT_REQUIRED,
                manifest.getQdrantCleanupStatus(),
                "Cleanup must not be scheduled while another indexing attempt is possible."
        );
    }


    @Test
    void shouldFailRagManifestAndScheduleCleanupWhenAttemptsAreExhausted() {

        UUID ownerId = insertUser();
        UUID objectId = insertActiveObject(ownerId);

        UUID jobId = insertRunningDocumentIndexingJob(
                ownerId,
                objectId,
                UUID.randomUUID(),
                Instant.now().minusSeconds(30),
                Instant.now().minusSeconds(120),
                3,
                3
        );

        insertRagManifest(ownerId, objectId, jobId);

        int recoveredCount = transactionTemplate.execute(
                transaction ->
                        aiJobService.recoverExpiredRunningJobs(10)
        );

        assertEquals(1, recoveredCount);

        AiJob recoveredJob = findJob(jobId);

        assertEquals(
                AiJobStatus.FAILED,
                recoveredJob.getStatus()
        );

        DocumentIndexVersion manifest = findManifest(jobId);

        assertEquals(
                DocumentIndexStatus.FAILED,
                manifest.getStatus()
        );

        assertEquals(
                QdrantCleanupStatus.PENDING,
                manifest.getQdrantCleanupStatus(),
                "Terminal indexing failure must schedule Qdrant cleanup."
        );
    }


    @Test
    void shouldFailRagManifestAndScheduleCleanupAfterExpiredCancellation() {

        UUID ownerId = insertUser();
        UUID objectId = insertActiveObject(ownerId);

        UUID jobId = insertRunningDocumentIndexingJob(
                ownerId,
                objectId,
                UUID.randomUUID(),
                Instant.now().minusSeconds(30),
                Instant.now().minusSeconds(120),
                1,
                3
        );

        insertRagManifest(ownerId, objectId, jobId);

        // Simulate a cancellation request whose worker lease expired.
        jdbcTemplate.update(
                "UPDATE ai_jobs SET status = ? WHERE id = ?",
                AiJobStatus.CANCELLING.name(),
                jobId
        );

        int recoveredCount = transactionTemplate.execute(
                transaction ->
                        aiJobService.recoverExpiredCancellations(10)
        );

        assertEquals(1, recoveredCount);

        AiJob recoveredJob = findJob(jobId);

        assertEquals(
                AiJobStatus.CANCELLED,
                recoveredJob.getStatus()
        );

        DocumentIndexVersion manifest = findManifest(jobId);

        assertEquals(
                DocumentIndexStatus.FAILED,
                manifest.getStatus()
        );

        assertEquals(
                QdrantCleanupStatus.PENDING,
                manifest.getQdrantCleanupStatus(),
                "Expired cancellation must schedule cleanup for the manifest."
        );
    }


    // ============================================================
    // TEST 4: TERMINAL JOBS MUST NOT BE RECOVERED
    // ============================================================

    @Test
    void shouldIgnoreCancelledAndCompletedJobs() {

        // Arrange.
        UUID ownerId = insertUser();

        UUID cancelledJobId = insertTerminalJob(
                ownerId,
                AiJobStatus.CANCELLED
        );

        UUID completedJobId = insertTerminalJob(
                ownerId,
                AiJobStatus.COMPLETED
        );

        // Act.
        int recoveredCount = transactionTemplate.execute(
                transaction ->
                        aiJobService.recoverExpiredRunningJobs(10)
        );

        // Assert.
        assertEquals(0, recoveredCount);

        assertEquals(
                AiJobStatus.CANCELLED,
                findJob(cancelledJobId).getStatus()
        );

        assertEquals(
                AiJobStatus.COMPLETED,
                findJob(completedJobId).getStatus()
        );
    }


    // ============================================================
    // TEST 5: RUNNING JOB WITHOUT A LEASE
    // ============================================================

    @Test
    void shouldRecoverRunningJobWithoutLease() {

        // Arrange.
        UUID ownerId = insertUser();

        UUID jobId = insertRunningJob(
                ownerId,
                null,
                null,
                Instant.now().minusSeconds(120),
                1,
                3
        );

        // Act.
        int recoveredCount = transactionTemplate.execute(
                transaction ->
                        aiJobService.recoverExpiredRunningJobs(10)
        );

        // Assert.
        assertEquals(1, recoveredCount);

        AiJob recoveredJob = findJob(jobId);

        assertEquals(
                AiJobStatus.QUEUED,
                recoveredJob.getStatus()
        );

        assertEquals(1, recoveredJob.getAttemptCount());

        assertNull(recoveredJob.getLeaseToken());

        assertNull(recoveredJob.getLeaseExpiresAt());
    }


    // ============================================================
    // TEST 6: CONCURRENT RECOVERY WORKERS
    // ============================================================

    @Test
    void shouldPreventConcurrentWorkersFromRecoveringSameJob()
            throws Exception {

        // Arrange: create exactly one abandoned job.
        UUID ownerId = insertUser();

        UUID jobId = insertRunningJob(
                ownerId,
                UUID.randomUUID(),
                Instant.now().minusSeconds(30),
                Instant.now().minusSeconds(120),
                1,
                3
        );

        CountDownLatch firstWorkerRecovered =
                new CountDownLatch(1);

        CountDownLatch releaseFirstWorker =
                new CountDownLatch(1);

        ExecutorService executor =
                Executors.newSingleThreadExecutor();

        try {

            /*
             * Worker 1 recovers the job but deliberately holds
             * its database transaction open.
             *
             * This keeps the PostgreSQL row lock active.
             */
            Future<Integer> firstWorker =
                    executor.submit(() ->
                            transactionTemplate.execute(transaction -> {

                                int recovered =
                                        aiJobService.recoverExpiredRunningJobs(10);

                                assertEquals(1, recovered);

                                firstWorkerRecovered.countDown();

                                try {

                                    if (!releaseFirstWorker.await(
                                            10,
                                            TimeUnit.SECONDS
                                    )) {

                                        throw new AssertionError(
                                                "First recovery worker was not released."
                                        );
                                    }

                                } catch (InterruptedException exception) {

                                    Thread.currentThread().interrupt();

                                    throw new RuntimeException(exception);
                                }

                                return recovered;
                            })
                    );

            assertTrue(
                    firstWorkerRecovered.await(
                            10,
                            TimeUnit.SECONDS
                    ),
                    "First recovery worker did not recover the job."
            );

            /*
             * Worker 2 attempts recovery while worker 1 still
             * owns the PostgreSQL row lock.
             *
             * SKIP LOCKED must prevent duplicate recovery.
             */
            int secondWorkerRecovered =
                    transactionTemplate.execute(
                            transaction ->
                                    aiJobService.recoverExpiredRunningJobs(10)
                    );

            assertEquals(
                    0,
                    secondWorkerRecovered,
                    "Second recovery worker must skip the locked job."
            );

            // Release worker 1 so its transaction can commit.
            releaseFirstWorker.countDown();

            int firstWorkerResult = firstWorker.get(
                    10,
                    TimeUnit.SECONDS
            );

            assertEquals(1, firstWorkerResult);

            // The job must have been recovered exactly once.
            AiJob recoveredJob = findJob(jobId);

            assertEquals(
                    AiJobStatus.QUEUED,
                    recoveredJob.getStatus()
            );

            assertEquals(1, recoveredJob.getAttemptCount());

        } finally {

            // Never leave worker 1 waiting if an assertion fails.
            releaseFirstWorker.countDown();

            executor.shutdownNow();
        }
    }


    // ============================================================
    // TEST 7: RECOVERY BATCH SIZE VALIDATION
    // ============================================================

    @Test
    void shouldRejectInvalidRecoveryBatchSize() {

        assertThrows(
                IllegalArgumentException.class,
                () -> aiJobService.recoverExpiredRunningJobs(0)
        );

        assertThrows(
                IllegalArgumentException.class,
                () -> aiJobService.recoverExpiredRunningJobs(101)
        );
    }




    // ============================================================
    // DATABASE FIXTURES
    // ============================================================

    /**
     * Inserts a valid user.
     *
     * ai_jobs.owner_id references users(id).
     */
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
                "recovery-test-" + UUID.randomUUID() + "@example.test",
                "test-password-hash"
        );

        return ownerId;
    }


    /**
     * Inserts a RUNNING job with the specified lease state.
     *
     * Supplying both lease values as null simulates an older
     * RUNNING job without heartbeat support.
     */
    private UUID insertRunningJob(
            UUID ownerId,
            UUID leaseToken,
            Instant leaseExpiresAt,
            Instant createdAt,
            int attemptCount,
            int maxAttempts
    ) {

        UUID jobId = UUID.randomUUID();

        Timestamp createdTimestamp = Timestamp.from(createdAt);

        Timestamp leaseExpirationTimestamp =
                leaseExpiresAt == null
                        ? null
                        : Timestamp.from(leaseExpiresAt);

        jdbcTemplate.update(
                """
                INSERT INTO ai_jobs (
                    id,
                    owner_id,
                    job_type,
                    status,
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
                    ?, ?, 'IMAGE_ANALYSIS', 'RUNNING',
                    '{}', ?, ?, ?, ?, ?, ?, ?, ?
                )
                """,
                jobId,
                ownerId,
                attemptCount,
                maxAttempts,
                createdTimestamp,
                createdTimestamp,
                createdTimestamp,
                createdTimestamp,
                leaseToken,
                leaseExpirationTimestamp
        );

        return jobId;
    }


    /**
     * Creates a persisted ACTIVE object for a document-indexing job.
     *
     * The object belongs to the test user and satisfies the
     * document_index_versions.object_id foreign key.
     */
    private UUID insertActiveObject(UUID ownerId) {

        StoredObject object = new StoredObject(
                "recovery-test-document.pdf",
                "application/pdf",
                128L,
                ownerId
        );

        object.markActive("a".repeat(64));

        return storedObjectRepository.saveAndFlush(object).getId();
    }


    /**
     * Inserts a RUNNING DOCUMENT_INDEXING job with an input object
     * and the specified lease state.
     */
    private UUID insertRunningDocumentIndexingJob(
            UUID ownerId,
            UUID objectId,
            UUID leaseToken,
            Instant leaseExpiresAt,
            Instant createdAt,
            int attemptCount,
            int maxAttempts
    ) {

        UUID jobId = UUID.randomUUID();

        Timestamp createdTimestamp = Timestamp.from(createdAt);

        Timestamp leaseExpirationTimestamp =
                leaseExpiresAt == null
                        ? null
                        : Timestamp.from(leaseExpiresAt);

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
                    ?, ?, 'DOCUMENT_INDEXING', 'RUNNING', ?,
                    '{}', ?, ?, ?, ?, ?, ?, ?, ?
                )
                """,
                jobId,
                ownerId,
                objectId,
                attemptCount,
                maxAttempts,
                createdTimestamp,
                createdTimestamp,
                createdTimestamp,
                createdTimestamp,
                leaseToken,
                leaseExpirationTimestamp
        );

        return jobId;
    }


    /**
     * Persists the INDEXING manifest associated with a document job.
     */
    private void insertRagManifest(
            UUID ownerId,
            UUID objectId,
            UUID jobId
    ) {

        DocumentIndexVersion manifest = new DocumentIndexVersion(
                ownerId,
                objectId,
                jobId,
                "a".repeat(64),
                DocumentSourceType.DOCUMENT
        );

        documentIndexVersionRepository.saveAndFlush(manifest);
    }


    /**
     * Loads the manifest after the lifecycle transaction commits.
     */
    private DocumentIndexVersion findManifest(UUID jobId) {

        return documentIndexVersionRepository.findByAiJobId(jobId)
                .orElseThrow(() ->
                        new AssertionError(
                                "Document index manifest not found for job: " + jobId
                        )
                );
    }


    /**
     * Inserts an already terminal job.
     */
    private UUID insertTerminalJob(
            UUID ownerId,
            AiJobStatus status
    ) {

        if (status != AiJobStatus.CANCELLED
                && status != AiJobStatus.COMPLETED) {

            throw new IllegalArgumentException(
                    "Only terminal statuses are supported."
            );
        }

        UUID jobId = UUID.randomUUID();

        Instant now = Instant.now();

        Timestamp timestamp = Timestamp.from(now);

        jdbcTemplate.update(
                """
                INSERT INTO ai_jobs (
                    id,
                    owner_id,
                    job_type,
                    status,
                    request_payload,
                    attempt_count,
                    max_attempts,
                    available_at,
                    created_at,
                    updated_at,
                    completed_at,
                    cancelled_at
                )
                VALUES (
                    ?, ?, 'IMAGE_ANALYSIS', ?,
                    '{}', 1, 3, ?, ?, ?, ?, ?
                )
                """,
                jobId,
                ownerId,
                status.name(),
                timestamp,
                timestamp,
                timestamp,
                status == AiJobStatus.COMPLETED ? timestamp : null,
                status == AiJobStatus.CANCELLED ? timestamp : null
        );

        return jobId;
    }


    /**
     * Retrieves a job after the recovery transaction commits.
     */
    private AiJob findJob(UUID jobId) {

        return aiJobRepository.findById(jobId)
                .orElseThrow(() ->
                        new AssertionError(
                                "AI job not found: " + jobId
                        )
                );
    }

    private static RagClient configuredRagClient() {

        RagClient ragClient = org.mockito.Mockito.mock(RagClient.class);

        org.mockito.Mockito.when(ragClient.isConfigured())
                .thenReturn(true);

        return ragClient;
    }
}