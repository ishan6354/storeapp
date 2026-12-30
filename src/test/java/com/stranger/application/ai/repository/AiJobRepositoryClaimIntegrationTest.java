package com.stranger.application.ai.repository;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.ai.domain.AiJobType;
import com.stranger.application.ai.rag.client.RagClient;
import com.stranger.application.ai.service.AiJobService;
import com.stranger.application.authentication.repository.UserRepository;
import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.exception.ObjectNotFoundException;

import com.stranger.application.ai.validation.DocumentIndexingValidator;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.ai.rag.repository.DocumentIndexVersionRepository;

import com.stranger.application.ai.rag.domain.DocumentIndexStatus;
import com.stranger.application.ai.rag.domain.DocumentIndexVersion;
import com.stranger.application.ai.rag.domain.DocumentSourceType;
import static org.mockito.Mockito.doAnswer;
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

import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.Timestamp;
import java.time.Instant;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;


/**
 * Integration tests for atomic AI job claiming.
 *
 * Uses an actual PostgreSQL database through Testcontainers.
 *
 * Tests:
 *
 * 1. Successfully claiming an available job.
 * 2. Preventing two workers from claiming the same job.
 * 3. Allowing concurrent workers to claim different jobs.
 * 4. Isolating different AI job types.
 * 5. Excluding jobs scheduled for the future.
 * 6. Excluding jobs that exhausted their attempts.
 */
@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AiJobRepositoryClaimIntegrationTest {

    // ============================================================
    // POSTGRESQL TEST CONTAINER
    // ============================================================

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

        // Apply the real StoreApp database migrations.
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


    @BeforeEach
    void setUp() {

        cleanupTestFixtures();

        // Reuse the actual PostgreSQL repository.
        // Only unrelated dependencies are mocked.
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
    // ============================================================
    // TEST: AI JOB CREATION AND OBJECT DELETION USE THE SAME ROW LOCK
    // ============================================================

    @Test
    void shouldSerializeAiJobCreationAgainstObjectDeletion() throws Exception {

        UUID ownerId = insertUser();

        // Create a real ACTIVE image object in PostgreSQL.
        StoredObject object = new StoredObject(
                "locking-test.png",
                "image/png",
                1024L,
                ownerId
        );
        object.markActive("a".repeat(64));

        UUID objectId = transactionTemplate.execute(
                transaction -> storedObjectRepository
                        .saveAndFlush(object)
                        .getId()
        );
        assertNotNull(objectId);

        CountDownLatch jobCreatedWhileLockHeld = new CountDownLatch(1);
        CountDownLatch allowJobTransactionToCommit = new CountDownLatch(1);
        CountDownLatch deletionAttemptStarted = new CountDownLatch(1);
        CountDownLatch deletionLockAcquired = new CountDownLatch(1);

        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            // Transaction A creates the AI job and deliberately keeps its
            // transaction open, so the input object's write lock remains held.
            Future<UUID> createJobFuture = executor.submit(() ->
                    transactionTemplate.execute(transaction -> {
                        AiJob job = aiJobService.createInternalImageAnalysisJob(
                                ownerId,
                                objectId
                        );

                        jobCreatedWhileLockHeld.countDown();

                        try {
                            if (!allowJobTransactionToCommit.await(10, TimeUnit.SECONDS)) {
                                throw new IllegalStateException(
                                        "Timed out waiting to release the AI job transaction."
                                );
                            }
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(
                                    "AI job transaction was interrupted.",
                                    exception
                            );
                        }

                        return job.getId();
                    })
            );

            assertTrue(
                    jobCreatedWhileLockHeld.await(10, TimeUnit.SECONDS),
                    "AI job creation did not reach the point where it holds the object lock."
            );

            // Transaction B follows the same row-locking lookup used by
            // ObjectDeletionCoordinatorService.beginDeletion().
            Future<Void> deletionFuture = executor.submit(() ->
                    transactionTemplate.execute(transaction -> {
                        deletionAttemptStarted.countDown();

                        StoredObject lockedObject = storedObjectRepository
                                .findForDeletion(objectId)
                                .orElseThrow();

                        deletionLockAcquired.countDown();
                        lockedObject.markDeleting();
                        storedObjectRepository.saveAndFlush(lockedObject);
                        return null;
                    })
            );

            assertTrue(
                    deletionAttemptStarted.await(10, TimeUnit.SECONDS),
                    "Deletion transaction did not start."
            );

            assertFalse(
                    deletionLockAcquired.await(500, TimeUnit.MILLISECONDS),
                    "Deletion acquired the object lock while AI job creation still held it."
            );

            // Let transaction A commit. Transaction B should then acquire
            // the lock and transition the object to DELETING.
            allowJobTransactionToCommit.countDown();

            UUID createdJobId = createJobFuture.get(10, TimeUnit.SECONDS);
            assertNotNull(createdJobId);

            deletionFuture.get(10, TimeUnit.SECONDS);

            assertEquals(
                    0L,
                    deletionLockAcquired.getCount(),
                    "Deletion should acquire the row lock after AI job creation commits."
            );

        } finally {
            // Prevent a failed assertion from leaving the first test thread blocked.
            allowJobTransactionToCommit.countDown();
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }

        ObjectStatus finalStatus = transactionTemplate.execute(
                transaction -> storedObjectRepository
                        .findById(objectId)
                        .orElseThrow()
                        .getStatus()
        );

        assertEquals(ObjectStatus.DELETING, finalStatus);

        // Once deletion has committed the DELETING state, another AI job
        // request for the same object must be rejected.
        assertThrows(
                ObjectNotFoundException.class,
                () -> transactionTemplate.execute(
                        transaction -> aiJobService.createInternalImageAnalysisJob(
                                ownerId,
                                objectId
                        )
                )
        );
    }

    @Test
    void shouldSerializeConcurrentPublicJobAdmissionsForSameUser()
            throws Exception {

        UUID ownerId = insertUser();

        // Start with four active public jobs.
        Instant now = Instant.now();

        for (int i = 0; i < 4; i++) {
            insertJobForObject(
                    ownerId,
                    null,
                    AiJobType.RAG_QUESTION,
                    now.plusMillis(i),
                    now.plusMillis(i),
                    0,
                    3
            );
        }

        CountDownLatch firstJobCreated = new CountDownLatch(1);
        CountDownLatch releaseFirstTransaction = new CountDownLatch(1);
        CountDownLatch secondAdmissionStarted = new CountDownLatch(1);

        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {

            // Transaction A acquires the user lock, counts four jobs,
            // creates the fifth job, and deliberately holds its lock.
            Future<UUID> firstFuture = executor.submit(() ->
                    transactionTemplate.execute(transaction -> {

                        AiJob job = aiJobService.createJob(
                                ownerId,
                                AiJobType.RAG_QUESTION,
                                null,
                                "{}"
                        );

                        firstJobCreated.countDown();

                        try {
                            if (!releaseFirstTransaction.await(
                                    10,
                                    TimeUnit.SECONDS
                            )) {
                                throw new IllegalStateException(
                                        "Timed out waiting to release the first transaction."
                                );
                            }
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();

                            throw new IllegalStateException(
                                    "First transaction was interrupted.",
                                    exception
                            );
                        }

                        return job.getId();
                    })
            );

            assertTrue(
                    firstJobCreated.await(10, TimeUnit.SECONDS),
                    "First transaction did not create its AI job."
            );

            // Transaction B attempts admission while A still holds
            // the user's PostgreSQL row lock.
            Future<Integer> secondFuture = executor.submit(() -> {

                try {
                    UUID jobId = transactionTemplate.execute(transaction -> {

                        secondAdmissionStarted.countDown();

                        return aiJobService.createJob(
                                ownerId,
                                AiJobType.RAG_QUESTION,
                                null,
                                "{}"
                        ).getId();
                    });

                    return jobId != null ? 201 : 500;

                } catch (ResponseStatusException exception) {
                    return exception.getStatusCode().value();
                }
            });

            assertTrue(
                    secondAdmissionStarted.await(10, TimeUnit.SECONDS),
                    "Second admission request did not start."
            );

            // The second request must wait for transaction A.
            assertFalse(
                    secondFuture.isDone(),
                    "Second admission completed while the first transaction held the user lock."
            );

            // Commit transaction A. Transaction B can now acquire
            // the lock and must observe five active jobs.
            releaseFirstTransaction.countDown();

            assertNotNull(firstFuture.get(10, TimeUnit.SECONDS));

            assertEquals(
                    429,
                    secondFuture.get(10, TimeUnit.SECONDS),
                    "Second request should be rejected with HTTP 429."
            );

        } finally {

            releaseFirstTransaction.countDown();

            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }

        // Verify the database contains exactly five active public jobs.
        Long activeJobs = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM ai_jobs
                WHERE owner_id = ?
                  AND job_type IN (
                      'DOCUMENT_INDEXING',
                      'RAG_QUESTION',
                      'IMAGE_GENERATION'
                  )
                  AND status IN (
                      'QUEUED',
                      'RUNNING',
                      'CANCELLING'
                  )
                """,
                Long.class,
                ownerId
        );

        assertEquals(5L, activeJobs);
    }

    // TEST 1: CLAIM AN AVAILABLE JOB
    // ============================================================

    @Test
    void shouldClaimAvailableImageAnalysisJob() {

        // Arrange.
        UUID ownerId = insertUser();

        UUID jobId = insertJob(
                ownerId,
                AiJobType.IMAGE_ANALYSIS,
                Instant.now().minusSeconds(10),
                Instant.now().minusSeconds(10),
                0,
                3
        );

        // Act.
        Optional<AiJob> result = transactionTemplate.execute(
                transaction ->
                        aiJobService.claimNextQueuedJob(
                                AiJobType.IMAGE_ANALYSIS
                        )
        );

        // Assert.
        assertTrue(result.isPresent());

        AiJob claimedJob = result.orElseThrow();

        assertEquals(jobId, claimedJob.getId());

        assertEquals(
                AiJobStatus.RUNNING,
                claimedJob.getStatus()
        );

        assertEquals(1, claimedJob.getAttemptCount());
    }


    // ============================================================
    // TEST 2: TWO WORKERS CANNOT CLAIM THE SAME JOB
    // ============================================================

    @Test
    void shouldPreventTwoWorkersFromClaimingTheSameJob()
            throws Exception {

        // Arrange: create exactly one available job.
        UUID ownerId = insertUser();

        UUID jobId = insertJob(
                ownerId,
                AiJobType.IMAGE_ANALYSIS,
                Instant.now().minusSeconds(10),
                Instant.now(),
                0,
                3
        );

        CountDownLatch firstWorkerClaimed =
                new CountDownLatch(1);

        CountDownLatch releaseFirstWorker =
                new CountDownLatch(1);

        ExecutorService executor =
                Executors.newSingleThreadExecutor();

        try {

            /*
             * Worker 1 claims the job and deliberately keeps
             * its PostgreSQL transaction open.
             *
             * This keeps the row lock active while worker 2
             * attempts to claim the same job.
             */
            Future<Optional<AiJob>> firstWorker =
                    executor.submit(() ->
                            transactionTemplate.execute(transaction -> {

                                Optional<AiJob> claimed =
                                        aiJobService.claimNextQueuedJob(
                                                AiJobType.IMAGE_ANALYSIS
                                        );

                                assertTrue(
                                        claimed.isPresent(),
                                        "First worker should claim the available job."
                                );

                                firstWorkerClaimed.countDown();

                                try {

                                    if (!releaseFirstWorker.await(
                                            10,
                                            TimeUnit.SECONDS
                                    )) {

                                        throw new AssertionError(
                                                "Worker 1 was not released."
                                        );
                                    }

                                } catch (InterruptedException exception) {

                                    Thread.currentThread().interrupt();

                                    throw new RuntimeException(exception);
                                }

                                return claimed;
                            })
                    );

            // Wait until worker 1 has successfully claimed the job.
            boolean firstWorkerSignalled =
                    firstWorkerClaimed.await(10, TimeUnit.SECONDS);

            if (!firstWorkerSignalled) {

                try {

                    // Retrieve the background worker's actual exception.
                    firstWorker.get(1, TimeUnit.SECONDS);

                    fail(
                            "First worker finished without signalling a successful claim."
                    );

                } catch (java.util.concurrent.ExecutionException exception) {

                    throw new AssertionError(
                            "First worker failed before successfully claiming the job.",
                            exception.getCause()
                    );

                } catch (java.util.concurrent.TimeoutException exception) {

                    throw new AssertionError(
                            "First worker did not claim the job or finish within 11 seconds.",
                            exception
                    );
                }
            }

            // Worker 2 attempts to claim the same job.
            Optional<AiJob> secondWorker =
                    transactionTemplate.execute(
                            transaction ->
                                    aiJobService.claimNextQueuedJob(
                                            AiJobType.IMAGE_ANALYSIS
                                    )
                    );

            // SKIP LOCKED must make the locked job invisible.
            assertTrue(
                    secondWorker.isEmpty(),
                    "Second worker must not claim the locked job."
            );

            // Allow worker 1 to finish its transaction.
            releaseFirstWorker.countDown();

            Optional<AiJob> firstResult =
                    firstWorker.get(10, TimeUnit.SECONDS);

            assertTrue(firstResult.isPresent());

            assertEquals(
                    jobId,
                    firstResult.orElseThrow().getId()
            );

        } finally {

            // Never leave worker 1 waiting if an assertion fails.
            releaseFirstWorker.countDown();

            executor.shutdownNow();
        }
    }


    // ============================================================
    // TEST 3: CONCURRENT WORKERS CLAIM DIFFERENT JOBS
    // ============================================================

    @Test
    void shouldAllowConcurrentWorkersToClaimDifferentJobs()
            throws Exception {

        // Arrange: create two available VLM jobs.
        UUID ownerId = insertUser();

        Instant now = Instant.now();

        UUID oldestJobId = insertJob(
                ownerId,
                AiJobType.IMAGE_ANALYSIS,
                now.minusSeconds(20),
                now,
                0,
                3
        );

        UUID secondJobId = insertJob(
                ownerId,
                AiJobType.IMAGE_ANALYSIS,
                now.minusSeconds(10),
                now,
                0,
                3
        );

        CountDownLatch firstWorkerClaimed =
                new CountDownLatch(1);

        CountDownLatch releaseFirstWorker =
                new CountDownLatch(1);

        ExecutorService executor =
                Executors.newSingleThreadExecutor();

        try {

            Future<Optional<AiJob>> firstWorker =
                    executor.submit(() ->
                            transactionTemplate.execute(transaction -> {

                                Optional<AiJob> claimed =
                                        aiJobService.claimNextQueuedJob(
                                                AiJobType.IMAGE_ANALYSIS
                                        );

                                firstWorkerClaimed.countDown();

                                try {

                                    if (!releaseFirstWorker.await(
                                            10,
                                            TimeUnit.SECONDS
                                    )) {

                                        throw new AssertionError(
                                                "Worker 1 was not released."
                                        );
                                    }

                                } catch (InterruptedException exception) {

                                    Thread.currentThread().interrupt();

                                    throw new RuntimeException(exception);
                                }

                                return claimed;
                            })
                    );

            assertTrue(
                    firstWorkerClaimed.await(10, TimeUnit.SECONDS)
            );

            // The second worker should skip the locked oldest job.
            Optional<AiJob> secondWorker =
                    transactionTemplate.execute(
                            transaction ->
                                    aiJobService.claimNextQueuedJob(
                                            AiJobType.IMAGE_ANALYSIS
                                    )
                    );

            assertTrue(secondWorker.isPresent());

            assertEquals(
                    secondJobId,
                    secondWorker.orElseThrow().getId()
            );

            releaseFirstWorker.countDown();

            Optional<AiJob> firstResult =
                    firstWorker.get(10, TimeUnit.SECONDS);

            assertTrue(firstResult.isPresent());

            assertEquals(
                    oldestJobId,
                    firstResult.orElseThrow().getId()
            );

            // Neither worker may receive the same job.
            assertNotEquals(
                    firstResult.orElseThrow().getId(),
                    secondWorker.orElseThrow().getId()
            );

        } finally {

            releaseFirstWorker.countDown();

            executor.shutdownNow();
        }
    }


    // ============================================================
    // TEST 4: JOB TYPE ISOLATION
    // ============================================================

    @Test
    void shouldOnlyClaimJobsMatchingRequestedType() {

        // Arrange.
        UUID ownerId = insertUser();

        // A document-indexing job is older.
        insertJob(
                ownerId,
                AiJobType.DOCUMENT_INDEXING,
                Instant.now().minusSeconds(30),
                Instant.now(),
                0,
                3
        );

        // The VLM job is newer.
        UUID vlmJobId = insertJob(
                ownerId,
                AiJobType.IMAGE_ANALYSIS,
                Instant.now().minusSeconds(10),
                Instant.now(),
                0,
                3
        );

        // Act.
        Optional<AiJob> result = transactionTemplate.execute(
                transaction ->
                        aiJobService.claimNextQueuedJob(
                                AiJobType.IMAGE_ANALYSIS
                        )
        );

        // Assert.
        assertTrue(result.isPresent());

        assertEquals(
                vlmJobId,
                result.orElseThrow().getId()
        );

        assertEquals(
                AiJobType.IMAGE_ANALYSIS,
                result.orElseThrow().getJobType()
        );
    }


    // ============================================================
    // TEST 5: FUTURE RETRY JOBS ARE NOT CLAIMED
    // ============================================================

    @Test
    void shouldNotClaimJobBeforeItsAvailableAtTimestamp() {

        // Arrange.
        UUID ownerId = insertUser();

        insertJob(
                ownerId,
                AiJobType.IMAGE_ANALYSIS,
                Instant.now().minusSeconds(10),
                Instant.now().plusSeconds(120),
                1,
                3
        );

        // Act.
        Optional<AiJob> result = transactionTemplate.execute(
                transaction ->
                        aiJobService.claimNextQueuedJob(
                                AiJobType.IMAGE_ANALYSIS
                        )
        );

        // Assert.
        assertTrue(result.isEmpty());
    }


    // ============================================================
    // TEST 6: EXHAUSTED JOBS ARE NOT CLAIMED
    // ============================================================

    @Test
    void shouldNotClaimJobThatExhaustedItsAttempts() {

        // Arrange.
        UUID ownerId = insertUser();

        insertJob(
                ownerId,
                AiJobType.IMAGE_ANALYSIS,
                Instant.now().minusSeconds(10),
                Instant.now(),
                3,
                3
        );

        // Act.
        Optional<AiJob> result = transactionTemplate.execute(
                transaction ->
                        aiJobService.claimNextQueuedJob(
                                AiJobType.IMAGE_ANALYSIS
                        )
        );

        // Assert.
        assertTrue(result.isEmpty());
    }


    // ============================================================

// ============================================================
// TEST: DOCUMENT INDEXING JOB AND MANIFEST ARE PERSISTED
// ============================================================

@Test
void shouldPersistDocumentIndexingManifestInPostgres() {

    UUID ownerId = insertUser();

    String checksum = "a".repeat(64);

    StoredObject object = new StoredObject(
            "manifest-integration-test.pdf",
            "application/pdf",
            1024L,
            ownerId
    );

    object.markActive(checksum);

    UUID objectId = transactionTemplate.execute(
            transaction ->
                    storedObjectRepository.saveAndFlush(object).getId()
    );

    assertNotNull(objectId);

    AiJob createdJob = transactionTemplate.execute(
            transaction ->
                    aiJobService.createJob(
                            ownerId,
                            AiJobType.DOCUMENT_INDEXING,
                            objectId,
                            "{}"
                    )
    );

    assertNotNull(createdJob);

    assertEquals(
            AiJobStatus.QUEUED,
            createdJob.getStatus()
    );

    // The manifest must be persisted and linked to this exact job.
    DocumentIndexVersion manifest =
            documentIndexVersionRepository
                    .findByAiJobId(createdJob.getId())
                    .orElseThrow(
                            () -> new AssertionError(
                                    "Indexing manifest was not persisted."
                            )
                    );

    assertNotNull(manifest.getId());

    assertEquals(ownerId, manifest.getOwnerId());
    assertEquals(objectId, manifest.getObjectId());

    assertEquals(
            createdJob.getId(),
            manifest.getAiJobId()
    );

    assertEquals(
            checksum,
            manifest.getDocumentChecksum()
    );

    assertEquals(
            DocumentSourceType.DOCUMENT,
            manifest.getSourceType()
    );

    assertEquals(
            DocumentIndexStatus.INDEXING,
            manifest.getStatus()
    );

    assertEquals(0, manifest.getChunkCount());

    Integer manifestCount = jdbcTemplate.queryForObject(
            """
            SELECT COUNT(*)
            FROM document_index_versions
            WHERE ai_job_id = ?
            """,
            Integer.class,
            createdJob.getId()
    );

    assertEquals(
            1,
            manifestCount,
            "Exactly one manifest must exist for the indexing job."
    );
}

// ============================================================
// TEST: MANIFEST FAILURE MUST ROLL BACK THE AI JOB
// ============================================================

@Test
void shouldRollbackAiJobWhenManifestPersistenceFails() {

    UUID ownerId = insertUser();

    String checksum = "b".repeat(64);

    StoredObject object = new StoredObject(
            "manifest-rollback-test.pdf",
            "application/pdf",
            1024L,
            ownerId
    );

    object.markActive(checksum);

    UUID objectId = transactionTemplate.execute(
            transaction ->
                    storedObjectRepository.saveAndFlush(object).getId()
    );

    assertNotNull(objectId);

    // Simulate a manifest repository failure.
    DocumentIndexVersionRepository failingRepository =
            mock(DocumentIndexVersionRepository.class);

    /*
     * Flush the real AI job INSERT before throwing.
     *
     * This ensures the test verifies an actual database rollback,
     * rather than merely verifying that an unflushed entity was discarded.
     */
    doAnswer(invocation -> {

        aiJobRepository.flush();

        throw new ManifestPersistenceFailure();

    }).when(failingRepository).save(
            org.mockito.ArgumentMatchers.any(
                    DocumentIndexVersion.class
            )
    );

    AiJobService failingService =  new AiJobService(
            aiJobRepository,
            storedObjectRepository,
            failingRepository,
            mock(ApplicationEventPublisher.class),
            new DocumentIndexingValidator(),
            userRepository,
            configuredRagClient()
    );

    assertThrows(
            ManifestPersistenceFailure.class,
            () -> transactionTemplate.execute(
                    transaction ->
                            failingService.createJob(
                                    ownerId,
                                    AiJobType.DOCUMENT_INDEXING,
                                    objectId,
                                    "{}"
                            )
            )
    );

    // The AI job INSERT must have been rolled back.
    Integer remainingJobs = jdbcTemplate.queryForObject(
            """
            SELECT COUNT(*)
            FROM ai_jobs
            WHERE owner_id = ?
              AND input_object_id = ?
              AND job_type = 'DOCUMENT_INDEXING'
            """,
            Integer.class,
            ownerId,
            objectId
    );

    assertEquals(
            0,
            remainingJobs,
            "The AI job must roll back when manifest persistence fails."
    );

    // No manifest should have been persisted either.
    Integer remainingManifests = jdbcTemplate.queryForObject(
            """
            SELECT COUNT(*)
            FROM document_index_versions
            WHERE owner_id = ?
              AND object_id = ?
            """,
            Integer.class,
            ownerId,
            objectId
    );

    assertEquals(0, remainingManifests);

    org.mockito.Mockito.verify(failingRepository).save(
            org.mockito.ArgumentMatchers.any(
                    DocumentIndexVersion.class
            )
    );
}

private static class ManifestPersistenceFailure
        extends RuntimeException {
}

    // DATABASE FIXTURES
    // ============================================================

    /**
     * Inserts a valid user.
     *
     * ai_jobs.owner_id references users(id), so every test
     * must create an owner before inserting an AI job.
     */
    /**
     * Removes only records created by this integration-test class.
     *
     * Claim queries search across all owners, so each test must
     * start without queued jobs left by previous test methods.
     *
     * Child records are deleted before their parent records.
     */
    // ============================================================
    // TEST: IMAGE ANALYSIS OBJECT-DELETION CANCELLATION
    // ============================================================

    @Test
    void shouldCancelQueuedImageAnalysisJobWhenSourceObjectIsDeleted() {

        UUID ownerId = insertUser();
        UUID objectId = UUID.randomUUID();

        UUID imageAnalysisJobId = insertJobForObject(
                ownerId,
                objectId,
                AiJobType.IMAGE_ANALYSIS,
                Instant.now().minusSeconds(10),
                Instant.now().minusSeconds(10),
                0,
                3
        );

        // A different job type for the same object must remain untouched.
        UUID unrelatedJobId = insertJobForObject(
                ownerId,
                objectId,
                AiJobType.RAG_QUESTION,
                Instant.now().minusSeconds(5),
                Instant.now().minusSeconds(5),
                0,
                3
        );

        // An image-analysis job belonging to another object must also remain untouched.
        UUID anotherObjectJobId = insertJobForObject(
                ownerId,
                UUID.randomUUID(),
                AiJobType.IMAGE_ANALYSIS,
                Instant.now(),
                Instant.now(),
                0,
                3
        );

        // Act.
        Boolean allJobsStopped = transactionTemplate.execute(
                transaction ->
                        aiJobService.cancelAiJobsForObject(ownerId, objectId)
        );

        // Assert.
        assertNotNull(allJobsStopped);
        assertTrue(allJobsStopped);

        assertEquals(
                AiJobStatus.CANCELLED.name(),
                findJobStatus(imageAnalysisJobId)
        );

        assertTrue(
                jdbcTemplate.queryForObject(
                        """
                        SELECT cancelled_at IS NOT NULL
                           AND lease_token IS NULL
                           AND lease_expires_at IS NULL
                        FROM ai_jobs
                        WHERE id = ?
                        """,
                        Boolean.class,
                        imageAnalysisJobId
                )
        );

        assertEquals(
                AiJobStatus.QUEUED.name(),
                findJobStatus(unrelatedJobId)
        );

        assertEquals(
                AiJobStatus.QUEUED.name(),
                findJobStatus(anotherObjectJobId)
        );
    }


    @Test
    void shouldWaitForImageAnalysisWorkerCancellationAcknowledgement() {

        UUID ownerId = insertUser();
        UUID objectId = UUID.randomUUID();

        UUID jobId = insertJobForObject(
                ownerId,
                objectId,
                AiJobType.IMAGE_ANALYSIS,
                Instant.now().minusSeconds(10),
                Instant.now().minusSeconds(10),
                0,
                3
        );

        UUID leaseToken = UUID.randomUUID();

        markJobRunning(
                jobId,
                leaseToken,
                Instant.now().plusSeconds(300)
        );

        // Act: deleting the source object requests cancellation.
        Boolean allJobsStopped = transactionTemplate.execute(
                transaction ->
                        aiJobService.cancelAiJobsForObject(ownerId, objectId)
        );

        // The service must wait because the worker still owns an active lease.
        assertNotNull(allJobsStopped);
        assertFalse(allJobsStopped);

        assertEquals(
                AiJobStatus.CANCELLING.name(),
                findJobStatus(jobId)
        );

        assertTrue(
                jdbcTemplate.queryForObject(
                        """
                        SELECT lease_token = ?
                           AND lease_expires_at > CURRENT_TIMESTAMP
                        FROM ai_jobs
                        WHERE id = ?
                        """,
                        Boolean.class,
                        leaseToken,
                        jobId
                )
        );

        // Act: the original worker acknowledges that it has stopped.
        AiJob acknowledgedJob = transactionTemplate.execute(
                transaction ->
                        aiJobService.acknowledgeCancellation(jobId, leaseToken)
        );

        // Assert.
        assertNotNull(acknowledgedJob);

        assertEquals(
                AiJobStatus.CANCELLED,
                acknowledgedJob.getStatus()
        );

        assertEquals(
                AiJobStatus.CANCELLED.name(),
                findJobStatus(jobId)
        );

        assertTrue(
                jdbcTemplate.queryForObject(
                        """
                        SELECT cancelled_at IS NOT NULL
                           AND lease_token IS NULL
                           AND lease_expires_at IS NULL
                        FROM ai_jobs
                        WHERE id = ?
                        """,
                        Boolean.class,
                        jobId
                )
        );
    }


    @Test
    void shouldRecoverImageAnalysisCancellationAfterWorkerLeaseExpires() {

        UUID ownerId = insertUser();
        UUID objectId = UUID.randomUUID();

        UUID jobId = insertJobForObject(
                ownerId,
                objectId,
                AiJobType.IMAGE_ANALYSIS,
                Instant.now().minusSeconds(10),
                Instant.now().minusSeconds(10),
                0,
                3
        );

        UUID leaseToken = UUID.randomUUID();

        markJobRunning(
                jobId,
                leaseToken,
                Instant.now().plusSeconds(300)
        );

        // First request cancellation while the worker still owns its lease.
        Boolean allJobsStopped = transactionTemplate.execute(
                transaction ->
                        aiJobService.cancelAiJobsForObject(ownerId, objectId)
        );

        assertNotNull(allJobsStopped);
        assertFalse(allJobsStopped);

        assertEquals(
                AiJobStatus.CANCELLING.name(),
                findJobStatus(jobId)
        );

        // Simulate the worker abandoning its cancellation request.
        jdbcTemplate.update(
                """
                UPDATE ai_jobs
                SET lease_expires_at = ?
                WHERE id = ?
                """,
                Timestamp.from(Instant.now().minusSeconds(10)),
                jobId
        );

        // Act: recover expired cancellation leases.
        Integer recoveredCount = transactionTemplate.execute(
                transaction ->
                        aiJobService.recoverExpiredCancellations(10)
        );

        // Assert.
        assertNotNull(recoveredCount);
        assertEquals(1, recoveredCount);

        assertEquals(
                AiJobStatus.CANCELLED.name(),
                findJobStatus(jobId)
        );

        assertTrue(
                jdbcTemplate.queryForObject(
                        """
                        SELECT cancelled_at IS NOT NULL
                           AND lease_token IS NULL
                           AND lease_expires_at IS NULL
                        FROM ai_jobs
                        WHERE id = ?
                        """,
                        Boolean.class,
                        jobId
                )
        );
    }


    private void markJobRunning(
            UUID jobId,
            UUID leaseToken,
            Instant leaseExpiresAt
    ) {

        transactionTemplate.executeWithoutResult(transaction -> {

            AiJob job = aiJobRepository.findById(jobId)
                    .orElseThrow();

            job.markRunning(leaseToken, leaseExpiresAt);

            aiJobRepository.saveAndFlush(job);
        });
    }


    private String findJobStatus(UUID jobId) {

        return jdbcTemplate.queryForObject(
                "SELECT status FROM ai_jobs WHERE id = ?",
                String.class,
                jobId
        );
    }

    private void cleanupTestFixtures() {

        jdbcTemplate.update("""
            DELETE FROM document_index_versions
            WHERE owner_id IN (
                SELECT id
                FROM users
                WHERE email LIKE 'ai-test-%@example.test'
            )
            """);

        jdbcTemplate.update("""
            DELETE FROM ai_jobs
            WHERE owner_id IN (
                SELECT id
                FROM users
                WHERE email LIKE 'ai-test-%@example.test'
            )
            """);

        jdbcTemplate.update("""
            DELETE FROM objects
            WHERE owner_id IN (
                SELECT id
                FROM users
                WHERE email LIKE 'ai-test-%@example.test'
            )
            """);

        jdbcTemplate.update("""
            DELETE FROM users
            WHERE email LIKE 'ai-test-%@example.test'
            """);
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
                "ai-test-" + UUID.randomUUID() + "@example.test",
                "test-password-hash"
        );

        return ownerId;
    }


    /**
     * Inserts an AI job with the requested scheduling state.
     *
     * All other columns use their database defaults.
     */
    private UUID insertJobForObject(
            UUID ownerId,
            UUID objectId,
            AiJobType jobType,
            Instant createdAt,
            Instant availableAt,
            int attemptCount,
            int maxAttempts
    ) {

        UUID jobId = UUID.randomUUID();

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
                    updated_at
                )
                VALUES (
                    ?, ?, ?, 'QUEUED', ?, '{}',
                    ?, ?, ?, ?, ?
                )
                """,

                jobId,
                ownerId,
                jobType.name(),
                objectId,
                attemptCount,
                maxAttempts,
                Timestamp.from(availableAt),
                Timestamp.from(createdAt),
                Timestamp.from(createdAt)
        );

        return jobId;
    }

    private UUID insertJob(
            UUID ownerId,
            AiJobType jobType,
            Instant createdAt,
            Instant availableAt,
            int attemptCount,
            int maxAttempts
    ) {

        UUID jobId = UUID.randomUUID();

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
                    updated_at
                )
                VALUES (
                    ?, ?, ?, 'QUEUED', ?, '{}',
                    ?, ?, ?, ?, ?
                )
                """,

                jobId,
                ownerId,
                jobType.name(),
                UUID.randomUUID(),
                attemptCount,
                maxAttempts,
                Timestamp.from(availableAt),
                Timestamp.from(createdAt),
                Timestamp.from(createdAt)
        );

        return jobId;
    }

    private static RagClient configuredRagClient() {

        RagClient ragClient = org.mockito.Mockito.mock(RagClient.class);

        org.mockito.Mockito.when(ragClient.isConfigured())
                .thenReturn(true);

        return ragClient;
    }
}