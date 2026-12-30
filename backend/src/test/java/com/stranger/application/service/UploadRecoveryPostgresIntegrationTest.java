package com.stranger.application.service;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;

import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadSessionRepository;

import com.stranger.application.storage.LocalObjectStorageService;
import com.stranger.application.storage.PartStorageService;

import com.stranger.application.worker.UploadCleanupWorker;

import org.junit.jupiter.api.AfterAll;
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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import java.time.Duration;
import java.time.Instant;

import java.util.Comparator;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers

// Import the actual recovery service and real filesystem services.
@Import({
        UploadRecoveryService.class,
        LocalObjectStorageService.class,
        PartStorageService.class
})

// Do not wrap the entire test in one transaction.
// Every repository/service operation must commit independently.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class UploadRecoveryPostgresIntegrationTest {

    // =========================================================
    // POSTGRESQL
    // =========================================================

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");


    // =========================================================
    // ISOLATED FILESYSTEM
    // =========================================================

    /*
     * Use a real temporary directory.
     *
     * Both storage services receive separate directories below
     * this root, just like StoreApp's normal storage configuration.
     */
    private static final Path TEST_ROOT = createTemporaryRoot();

    private static final Path OBJECTS_ROOT =
            TEST_ROOT.resolve("objects");

    private static final Path UPLOADS_ROOT =
            TEST_ROOT.resolve("uploads");


    private static final String CHECKSUM =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    private static final long CHUNK_SIZE = 1024;

    private static final int TOTAL_PARTS = 2;


    // =========================================================
    // AUTOWIRED PRODUCTION COMPONENTS
    // =========================================================

    @Autowired
    private StoredObjectRepository objectRepository;

    @Autowired
    private UploadSessionRepository sessionRepository;

    @Autowired
    private UploadRecoveryService recoveryService;

    @Autowired
    private LocalObjectStorageService storageService;

    @Autowired
    private PartStorageService partStorageService;

    @Autowired
    private JdbcTemplate jdbcTemplate;


    // =========================================================
    // DATABASE AND FILESYSTEM CONFIGURATION
    // =========================================================

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {

        // Configure the isolated PostgreSQL container.
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        registry.add(
                "spring.datasource.driver-class-name",
                POSTGRES::getDriverClassName
        );

        // Run StoreApp's real database migrations.
        registry.add("spring.liquibase.enabled", () -> true);

        registry.add(
                "spring.liquibase.change-log",
                () -> "classpath:/db/changelog/db.changelog-master.yaml"
        );

        // Redirect physical storage into isolated test directories.
        registry.add(
                "storeapp.storage.root",
                () -> OBJECTS_ROOT.toString()
        );

        registry.add(
                "storeapp.storage.upload-root",
                () -> UPLOADS_ROOT.toString()
        );
    }


    // =========================================================
    // TEST 1: REAL WORKER RECOVERS EXPIRED COMPLETION
    // =========================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void workerShouldRecoverExpiredCompletionAndPreserveParts()
            throws Exception {

        Instant now = Instant.now();

        // Create one upload whose completion lease has expired.
        UploadFixture expiredUpload =
                createCompletingUpload(now.minus(Duration.ofMinutes(5)), false);

        // Create another upload whose completion lease remains active.
        UploadFixture activeLeaseUpload =
                createCompletingUpload(now.plus(Duration.ofMinutes(10)), false);

        // Simulate incomplete final files left by interrupted coordinators.
        storeIncompleteObject(expiredUpload.objectId());
        storeIncompleteObject(activeLeaseUpload.objectId());

        // Create the original multipart data for the expired upload.
        storeOriginalParts(expiredUpload.uploadId());

        /*
         * Construct the actual worker.
         *
         * The recovery service and PostgreSQL repositories are real.
         * Other worker dependencies are mocked because this test only
         * exercises recoverInterruptedCompletions().
         */
        UploadCleanupWorker worker = new UploadCleanupWorker(
                sessionRepository,
                mock(UploadSessionService.class),
                recoveryService,
                mock(UploadCleanupService.class),
                mock(ObjectService.class),
                7L,
                30L
        );

        // Execute the same recovery method called by the scheduler.
        worker.recoverInterruptedCompletions();


        // -----------------------------------------------------
        // VERIFY THE EXPIRED UPLOAD
        // -----------------------------------------------------

        UploadSession recoveredSession =
                sessionRepository.findById(expiredUpload.uploadId())
                        .orElseThrow();

        assertEquals(
                UploadStatus.IN_PROGRESS,
                recoveredSession.getStatus(),
                "An expired completion should return to IN_PROGRESS."
        );

        assertNull(
                recoveredSession.getCompletionLeaseUntil(),
                "The expired completion lease must be cleared."
        );

        assertNull(
                recoveredSession.getCompletionLeaseToken(),
                "The expired completion token must be cleared."
        );


        StoredObject recoveredObject =
                objectRepository.findById(expiredUpload.objectId())
                        .orElseThrow();

        assertEquals(
                ObjectStatus.UPLOADING,
                recoveredObject.getStatus(),
                "The incomplete object should remain UPLOADING."
        );

        assertFalse(
                Files.exists(objectPath(expiredUpload.objectId())),
                "The incomplete final object must be deleted."
        );


        // -----------------------------------------------------
        // VERIFY ORIGINAL UPLOADED PARTS SURVIVE
        // -----------------------------------------------------

        assertEquals(
                Set.of(1, 2),
                partStorageService.listStoredPartNumbers(
                        expiredUpload.uploadId()
                ),
                "Both original uploaded parts must survive recovery."
        );

        assertEquals(
                "original-part-1",
                readPart(expiredUpload.uploadId(), 1)
        );

        assertEquals(
                "original-part-2",
                readPart(expiredUpload.uploadId(), 2)
        );


        // -----------------------------------------------------
        // VERIFY THE ACTIVE LEASE WAS NOT RECOVERED
        // -----------------------------------------------------

        UploadSession stillCompletingSession =
                sessionRepository.findById(activeLeaseUpload.uploadId())
                        .orElseThrow();

        assertEquals(
                UploadStatus.COMPLETING,
                stillCompletingSession.getStatus(),
                "A session with an active lease must remain COMPLETING."
        );

        assertTrue(
                stillCompletingSession.getCompletionLeaseUntil()
                        .isAfter(Instant.now()),
                "The original active lease must remain unchanged."
        );

        assertTrue(
                Files.exists(objectPath(activeLeaseUpload.objectId())),
                "The active completion's final file must remain untouched."
        );
    }


    // =========================================================
    // TEST 2: NEVER DELETE AN ALREADY ACTIVE OBJECT
    // =========================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void workerShouldNotDeleteObjectAlreadyMarkedActive()
            throws Exception {

        // The upload completion lease has expired.
        UploadFixture fixture =
                createCompletingUpload(
                        Instant.now().minus(Duration.ofMinutes(5)),
                        true
                );

        // Store a physical file representing the completed object.
        storeIncompleteObject(fixture.objectId());

        // Construct the real recovery worker.
        UploadCleanupWorker worker = new UploadCleanupWorker(
                sessionRepository,
                mock(UploadSessionService.class),
                recoveryService,
                mock(UploadCleanupService.class),
                mock(ObjectService.class),
                7L,
                30L
        );

        // The worker finds the expired session, but the recovery
        // service must reject deletion because its object is ACTIVE.
        worker.recoverInterruptedCompletions();

        // Verify that the database object is still ACTIVE.
        StoredObject object =
                objectRepository.findById(fixture.objectId())
                        .orElseThrow();

        assertEquals(
                ObjectStatus.ACTIVE,
                object.getStatus()
        );

        // The physical file must remain.
        assertTrue(
                Files.exists(objectPath(fixture.objectId())),
                "Recovery must never remove an ACTIVE object's file."
        );

        // The session must not be reset.
        UploadSession session =
                sessionRepository.findById(fixture.uploadId())
                        .orElseThrow();

        assertEquals(
                UploadStatus.COMPLETING,
                session.getStatus()
        );
    }


    // =========================================================
    // TEST 3: TWO RECOVERY OPERATIONS COMPETE FOR ONE SESSION
    // =========================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void concurrentRecoveryShouldAllowOnlyOneSuccessfulRecovery()
            throws Exception {

        Instant now = Instant.now();

        UploadFixture fixture =
                createCompletingUpload(
                        now.minus(Duration.ofMinutes(5)),
                        false
                );

        storeIncompleteObject(fixture.objectId());
        storeOriginalParts(fixture.uploadId());

        // Both threads must become ready before either starts.
        CountDownLatch ready = new CountDownLatch(2);

        CountDownLatch start = new CountDownLatch(1);

        ExecutorService executor =
                Executors.newFixedThreadPool(2);

        try {

            // Recovery worker 1 attempts the same upload session.
            Future<Boolean> recoveryOne = executor.submit(() ->
                    attemptRecovery(
                            fixture.uploadId(),
                            now,
                            ready,
                            start
                    )
            );

            // Recovery worker 2 attempts the same upload session.
            Future<Boolean> recoveryTwo = executor.submit(() ->
                    attemptRecovery(
                            fixture.uploadId(),
                            now,
                            ready,
                            start
                    )
            );

            assertTrue(
                    ready.await(10, TimeUnit.SECONDS),
                    "Both recovery workers should become ready."
            );

            // Start both database transactions.
            start.countDown();

            boolean resultOne = recoveryOne.get(15, TimeUnit.SECONDS);

            boolean resultTwo = recoveryTwo.get(15, TimeUnit.SECONDS);

            int successfulRecoveries =
                    (resultOne ? 1 : 0)
                            + (resultTwo ? 1 : 0);

            assertEquals(
                    1,
                    successfulRecoveries,
                    "Exactly one recovery operation should change the session."
            );


            // -------------------------------------------------
            // VERIFY PERSISTED DATABASE STATE
            // -------------------------------------------------

            UploadSession recoveredSession =
                    sessionRepository.findById(fixture.uploadId())
                            .orElseThrow();

            assertEquals(
                    UploadStatus.IN_PROGRESS,
                    recoveredSession.getStatus()
            );

            assertNull(
                    recoveredSession.getCompletionLeaseUntil()
            );
            assertNull(
                    recoveredSession.getCompletionLeaseToken(),
                    "The expired completion token must be cleared."
            );


            // -------------------------------------------------
            // VERIFY PHYSICAL STORAGE STATE
            // -------------------------------------------------

            assertFalse(
                    Files.exists(objectPath(fixture.objectId()))
            );

            assertEquals(
                    Set.of(1, 2),
                    partStorageService.listStoredPartNumbers(
                            fixture.uploadId()
                    ),
                    "Concurrent recovery must preserve uploaded parts."
            );

        } finally {

            // Always release both threads if an assertion fails.
            start.countDown();

            executor.shutdownNow();

            assertTrue(
                    executor.awaitTermination(5, TimeUnit.SECONDS),
                    "Recovery-test threads should terminate."
            );
        }
    }


    // =========================================================
    // CONCURRENT RECOVERY HELPER
    // =========================================================

    private boolean attemptRecovery(
            UUID uploadId,
            Instant now,
            CountDownLatch ready,
            CountDownLatch start
    ) throws Exception {

        ready.countDown();

        if (!start.await(10, TimeUnit.SECONDS)) {

            throw new IllegalStateException(
                    "Timed out waiting for concurrent recovery start."
            );
        }

        // Call the real Spring transactional service proxy.
        return recoveryService.recoverExpiredCompletion(
                uploadId,
                now
        );
    }


    // =========================================================
    // DATABASE FIXTURE
    // =========================================================

    private UploadFixture createCompletingUpload(
            Instant leaseUntil,
            boolean alreadyActive
    ) {

        UUID ownerId = UUID.randomUUID();

        // Satisfy the objects.owner_id foreign-key constraint.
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
                "upload-recovery-" + ownerId + "@example.test",
                "integration-test-password-hash"
        );

        // Create an actual database-backed object.
        StoredObject object = new StoredObject(
                "upload-recovery-test.bin",
                "application/octet-stream",
                2048L,
                ownerId
        );

        // Simulate a successful completion for the ACTIVE-object test.
        if (alreadyActive) {
            object.markActive(CHECKSUM);
        }

        object = objectRepository.saveAndFlush(object);

        // Create the associated upload session.
        UploadSession session = new UploadSession(
                object.getId(),
                CHUNK_SIZE,
                TOTAL_PARTS,
                Instant.now().plus(Duration.ofHours(1))
        );

        session.markCompleting(
                UUID.randomUUID(),
                leaseUntil
        );

        session = sessionRepository.saveAndFlush(session);

        return new UploadFixture(
                object.getId(),
                session.getId()
        );
    }


    // =========================================================
    // PHYSICAL FILE FIXTURES
    // =========================================================

    private void storeIncompleteObject(UUID objectId)
            throws IOException {

        byte[] content = "incomplete-final-object"
                .getBytes(StandardCharsets.UTF_8);

        try (InputStream input = new ByteArrayInputStream(content)) {

            storageService.store(objectId, input);
        }
    }


    private void storeOriginalParts(UUID uploadId)
            throws IOException {

        try (InputStream partOne = new ByteArrayInputStream(
                "original-part-1".getBytes(StandardCharsets.UTF_8)
        )) {

            partStorageService.storePart(
                    uploadId,
                    1,
                    partOne
            );
        }

        try (InputStream partTwo = new ByteArrayInputStream(
                "original-part-2".getBytes(StandardCharsets.UTF_8)
        )) {

            partStorageService.storePart(
                    uploadId,
                    2,
                    partTwo
            );
        }
    }


    private String readPart(
            UUID uploadId,
            int partNumber
    ) throws IOException {

        try (InputStream input = partStorageService
                .loadPart(uploadId, partNumber)
                .getInputStream()) {

            return new String(
                    input.readAllBytes(),
                    StandardCharsets.UTF_8
            );
        }
    }


    private Path objectPath(UUID objectId) {

        return OBJECTS_ROOT.resolve(objectId.toString());
    }


    // =========================================================
    // TEST DATA RECORD
    // =========================================================

    private record UploadFixture(
            UUID objectId,
            UUID uploadId
    ) {}


    // =========================================================
    // TEMPORARY DIRECTORY LIFECYCLE
    // =========================================================

    private static Path createTemporaryRoot() {

        try {

            return Files.createTempDirectory(
                    "storeapp-upload-recovery-integration-"
            );

        } catch (IOException exception) {

            throw new ExceptionInInitializerError(exception);
        }
    }


    @AfterAll
    static void deleteTemporaryRoot() throws IOException {

        if (!Files.exists(TEST_ROOT)) {
            return;
        }

        // Delete files first and then their parent directories.
        try (Stream<Path> paths = Files.walk(TEST_ROOT)) {

            for (Path path : paths
                    .sorted(Comparator.reverseOrder())
                    .toList()) {

                Files.deleteIfExists(path);
            }
        }
    }
}