package com.stranger.application.service;

import com.stranger.application.ai.rag.service.RagObjectDeletionService;

import com.stranger.application.ai.service.AiJobService;
import com.stranger.application.cache.ObjectMetadataCacheService;
import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StorageMode;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.exception.ObjectStateConflictException;
import com.stranger.application.metrics.StoreAppMetrics;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.storage.LocalObjectStorageService;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
@Import(ObjectDeletionCoordinatorService.class)

// Ensure repository operations commit independently.
// This simulates separate requests handled by two coordinators.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LocalObjectMultiCoordinatorIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");

    @Autowired
    private StoredObjectRepository objectRepository;

    @Autowired
    private ObjectDeletionCoordinatorService realDeletionCoordinatorService;

    @MockitoBean
    private RagObjectDeletionService ragObjectDeletionService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // JUnit creates an isolated shared filesystem directory.
    @TempDir
    Path temporaryDirectory;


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
    // TEST: UPLOAD ON COORDINATOR 1, DOWNLOAD ON COORDINATOR 2
    // =========================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldAllowSecondCoordinatorToDownloadLocalObject()
            throws Exception {

        // -----------------------------------------------------
        // 1. CONFIGURE THE SHARED FILESYSTEM
        // -----------------------------------------------------

        Path sharedObjectsPath =
                temporaryDirectory.resolve("shared-objects");

        Files.createDirectories(sharedObjectsPath);

        /*
         * Create two independent storage-service instances.
         *
         * Both coordinators use exactly the same filesystem path.
         */
        LocalObjectStorageService coordinatorOneStorage =
                new LocalObjectStorageService(
                        sharedObjectsPath.toString()
                );

        LocalObjectStorageService coordinatorTwoStorage =
                new LocalObjectStorageService(
                        sharedObjectsPath.toString()
                );


        // -----------------------------------------------------
        // 2. CREATE TWO COORDINATOR SERVICE INSTANCES
        // -----------------------------------------------------

        ObjectService coordinatorOne =
                createCoordinator(coordinatorOneStorage);

        ObjectService coordinatorTwo =
                createCoordinator(coordinatorTwoStorage);


        // -----------------------------------------------------
        // 3. PREPARE A FILE TO UPLOAD
        // -----------------------------------------------------

        UUID ownerId = UUID.randomUUID();
        // Create the referenced user before uploading the object.
// The objects.owner_id foreign key requires this user to exist.
        insertUser(ownerId);

        byte[] expectedContent = (
                "StoreApp multi-coordinator LOCAL storage test.\n"
                        + "Coordinator 1 uploads this object.\n"
                        + "Coordinator 2 downloads the same object.\n"
        ).getBytes(java.nio.charset.StandardCharsets.UTF_8);

        MockMultipartFile uploadedFile =
                new MockMultipartFile(
                        "file",
                        "shared-object.txt",
                        "text/plain",
                        expectedContent
                );


        // -----------------------------------------------------
        // 4. UPLOAD THROUGH COORDINATOR 1
        // -----------------------------------------------------

        var uploadedObject = coordinatorOne.upload(
                uploadedFile,
                ownerId
        );

        UUID objectId = uploadedObject.getId();

        assertNotNull(objectId);

        assertEquals(
                StorageMode.LOCAL,
                uploadedObject.getStorageMode()
        );

        assertNotNull(
                uploadedObject.getChecksumSha256(),
                "The upload should store its SHA-256 checksum."
        );


        // -----------------------------------------------------
        // 5. VERIFY THE PHYSICAL FILE EXISTS IN SHARED STORAGE
        // -----------------------------------------------------

        Path physicalFile =
                sharedObjectsPath.resolve(objectId.toString());

        assertTrue(
                Files.isRegularFile(physicalFile),
                "Coordinator 1 should create the object in shared storage."
        );

        assertArrayEquals(
                expectedContent,
                Files.readAllBytes(physicalFile)
        );


        // -----------------------------------------------------
        // 6. DOWNLOAD THROUGH COORDINATOR 2
        // -----------------------------------------------------

        /*
         * Coordinator 2 performs its own PostgreSQL lookup.
         *
         * Its LocalObjectStorageService instance loads the file
         * using the shared filesystem location.
         */
        var downloadedObject = coordinatorTwo.download(
                objectId,
                ownerId
        );

        assertEquals(
                objectId,
                downloadedObject.metadata().getId()
        );

        assertEquals(
                uploadedObject.getChecksumSha256(),
                downloadedObject.metadata().getChecksumSha256()
        );


        // -----------------------------------------------------
        // 7. VERIFY THE DOWNLOADED CONTENT
        // -----------------------------------------------------

        byte[] downloadedContent;

        try (InputStream input =
                     downloadedObject.resource().getInputStream()) {

            downloadedContent = input.readAllBytes();
        }

        assertArrayEquals(
                expectedContent,
                downloadedContent,
                "Coordinator 2 must retrieve the exact uploaded content."
        );


        // -----------------------------------------------------
        // 8. VERIFY THE SECOND COORDINATOR'S FILESYSTEM ACCESS
        // -----------------------------------------------------

        assertEquals(
                uploadedObject.getChecksumSha256(),
                coordinatorTwoStorage.calculateChecksum(objectId),
                "Coordinator 2 must calculate the same file checksum."
        );

        assertTrue(
                Files.isRegularFile(physicalFile),
                "The object must remain present in shared storage."
        );

        System.out.println(
                "LOCAL multi-coordinator test passed. Object ID: "
                        + objectId
        );
    }

    // =========================================================

    // =========================================================
    // TEST: LOCAL UPLOAD AND CROSS-COORDINATOR DELETION
    // =========================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldRejectDeletionByAnotherCoordinatorWhileLocalUploadIsInProgress()
            throws Exception {

        Path sharedObjectsPath =
                temporaryDirectory.resolve("concurrent-shared-objects");

        Files.createDirectories(sharedObjectsPath);

        UUID ownerId = UUID.randomUUID();
        insertUser(ownerId);

        byte[] contents = (
                "Cross-coordinator local upload and deletion test."
        ).getBytes(StandardCharsets.UTF_8);

        CountDownLatch storageOperationStarted = new CountDownLatch(1);
        CountDownLatch allowStorageToContinue = new CountDownLatch(1);

        AtomicReference<UUID> uploadingObjectId =
                new AtomicReference<>();

        /*
         * Pause coordinator 1 immediately before physical storage.
         * The UPLOADING database record has already been persisted.
         */
        LocalObjectStorageService blockingStorage =
                new LocalObjectStorageService(sharedObjectsPath.toString()) {

                    @Override
                    public String store(
                            UUID objectId,
                            InputStream input
                    ) throws IOException {

                        uploadingObjectId.set(objectId);
                        storageOperationStarted.countDown();

                        try {

                            if (!allowStorageToContinue.await(
                                    20,
                                    TimeUnit.SECONDS
                            )) {

                                throw new IOException(
                                        "Timed out waiting to continue local storage."
                                );
                            }

                        } catch (InterruptedException exception) {

                            Thread.currentThread().interrupt();

                            throw new IOException(
                                    "Local storage operation was interrupted.",
                                    exception
                            );
                        }

                        return super.store(objectId, input);
                    }
                };

        ObjectService coordinatorOne =
                createCoordinator(blockingStorage);

        MockMultipartFile uploadedFile =
                new MockMultipartFile(
                        "file",
                        "concurrent-object.txt",
                        "text/plain",
                        contents
                );

        ExecutorService executor =
                Executors.newSingleThreadExecutor();

        try {

            Future<?> uploadFuture = executor.submit(
                    () -> coordinatorOne.upload(
                            uploadedFile,
                            ownerId
                    )
            );

            assertTrue(
                    storageOperationStarted.await(
                            10,
                            TimeUnit.SECONDS
                    ),
                    "Coordinator 1 must reach the local storage operation."
            );

            UUID objectId = uploadingObjectId.get();

            assertNotNull(objectId);

            // Verify that the initial database state is committed.
            assertEquals(
                    ObjectStatus.UPLOADING,
                    objectRepository.findById(objectId)
                            .orElseThrow()
                            .getStatus()
            );

            // Physical storage has not started yet.
            assertFalse(
                    Files.exists(sharedObjectsPath.resolve(objectId.toString()))
            );

            /*
             * Coordinator 2 uses the real PostgreSQL-backed deletion
             * coordinator instead of the mock used by the existing fixture.
             */
            assertThrows(
                    ObjectStateConflictException.class,
                    () -> realDeletionCoordinatorService.beginDeletion(objectId),
                    "Deletion must be rejected while the object is UPLOADING."
            );

            var stillUploading = objectRepository.findById(objectId)
                    .orElseThrow();

            assertEquals(
                    ObjectStatus.UPLOADING,
                    stillUploading.getStatus()
            );

            assertNull(
                    stillUploading.getDeletionLeaseToken(),
                    "Rejected deletion must not acquire a lease."
            );

            // Resume coordinator 1's physical upload.
            allowStorageToContinue.countDown();

            uploadFuture.get(10, TimeUnit.SECONDS);

            var activeObject = objectRepository.findById(objectId)
                    .orElseThrow();

            assertEquals(
                    ObjectStatus.ACTIVE,
                    activeObject.getStatus()
            );

            assertTrue(
                    Files.isRegularFile(
                            sharedObjectsPath.resolve(objectId.toString())
                    ),
                    "The uploaded file must exist in shared storage."
            );

        } finally {

            allowStorageToContinue.countDown();

            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

// USER DATABASE FIXTURE
// =========================================================

    /**
     * Inserts a valid test user.
     *
     * Objects reference users through objects.owner_id.
     * A unique email prevents conflicts between test executions.
     */
    private void insertUser(UUID userId) {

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
                userId,
                "local-multi-coordinator-" + userId + "@example.test",
                "integration-test-password-hash"
        );
    }


    // =========================================================
    // COORDINATOR FACTORY
    // =========================================================

    /**
     * Creates a separate ObjectService instance representing
     * one coordinator.
     *
     * The repository is shared because both coordinators use
     * the same PostgreSQL database.
     *
     * The storage service is provided separately so that
     * each coordinator has its own storage-service instance.
     */
    private ObjectService createCoordinator(
            LocalObjectStorageService storageService
    ) {

        RagObjectDeletionService ragObjectDeletionService =
                mock(RagObjectDeletionService.class);

        when(ragObjectDeletionService.prepareForObjectDeletion(
                any(UUID.class),
                any(UUID.class)
        )).thenReturn(true);

        AiJobService aiJobService = mock(AiJobService.class);

        /*
         * This integration test uses text files, so VLM analysis
         * is unnecessary. Simulate activation using real PostgreSQL.
         */
        when(aiJobService.activateLocalUploadAndQueueImageAnalysis(
                any(UUID.class),
                any(UUID.class),
                anyString()
        )).thenAnswer(invocation -> {

            UUID ownerId = invocation.getArgument(0);
            UUID objectId = invocation.getArgument(1);
            String checksum = invocation.getArgument(2);

            StoredObject object = objectRepository
                    .findByIdAndOwnerId(objectId, ownerId)
                    .orElseThrow();

            object.markActive(checksum);

            return objectRepository.saveAndFlush(object);
        });

        return new ObjectService(
                objectRepository,
                storageService,
                mock(DistributedObjectDownloadService.class),
                mock(ObjectMetadataCacheService.class),
                mock(ChunkAvailabilityService.class),
                mock(DistributedObjectDeletionService.class),
                mock(ObjectDeletionCoordinatorService.class),
                mock(DeletionLeaseHeartbeatService.class),
                mock(StoreAppMetrics.class),
                ragObjectDeletionService,
                new UploadSizeValidator(1073741824L),
                aiJobService,
                mock(
                        LocalObjectUploadCompletionService.class,
                        invocation -> {
                            UUID uploadOwnerId = invocation.getArgument(0);
                            UUID uploadObjectId = invocation.getArgument(1);
                            java.io.InputStream input = invocation.getArgument(2);

                            String checksum = storageService.store(
                                    uploadObjectId,
                                    input
                            );

                            return aiJobService.activateLocalUploadAndQueueImageAnalysis(
                                    uploadOwnerId,
                                    uploadObjectId,
                                    checksum
                            );
                        }
                )
        );
    }}