package com.stranger.application.service;

import com.stranger.application.ai.service.AiJobService;
import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StorageMode;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.domain.UploadPart;
import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;

import com.stranger.application.metrics.StoreAppMetrics;

import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadPartRepository;
import com.stranger.application.repository.UploadSessionRepository;

import com.stranger.application.service.records.UploadCompletionResult;

import com.stranger.application.storage.LocalObjectStorageService;
import com.stranger.application.storage.PartStorageService;
import com.stranger.application.storage.StoredPart;

import org.junit.jupiter.api.AfterAll;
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

import java.security.MessageDigest;

import java.time.Duration;
import java.time.Instant;

import java.util.Comparator;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;


@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers

// Import actual transactional services and filesystem components.
@Import({
        UploadSessionService.class,
        UploadSizeValidator.class,
        UploadRecoveryService.class,
        LocalObjectStorageService.class,
        PartStorageService.class
})

// Each service operation must use its own database transaction.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class UploadCompletionAfterRecoveryIntegrationTest {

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
    // TEMPORARY FILESYSTEM
    // =========================================================

    private static final Path TEST_ROOT = createTemporaryRoot();

    private static final Path OBJECTS_ROOT =
            TEST_ROOT.resolve("objects");

    private static final Path UPLOADS_ROOT =
            TEST_ROOT.resolve("uploads");


    // =========================================================
    // TEST CONFIGURATION
    // =========================================================

    private static final long CHUNK_SIZE = 1024;

    private static final String CONTENT_TYPE =
            "application/octet-stream";

    private static final byte[] ORIGINAL_CONTENT =
            (
                    "StoreApp upload recovery integration test. "
                            + "The original uploaded part must survive "
                            + "an interrupted completion and be reusable."
            ).getBytes(StandardCharsets.UTF_8);


    // =========================================================
    // REAL DATABASE COMPONENTS
    // =========================================================

    @Autowired
    private StoredObjectRepository objectRepository;

    @Autowired
    private UploadSessionRepository sessionRepository;

    @Autowired
    private UploadPartRepository partRepository;

    @Autowired
    private UploadSessionService sessionService;

    @Autowired
    private UploadRecoveryService recoveryService;

    @Autowired
    private LocalObjectStorageService storageService;

    @Autowired
    private PartStorageService partStorageService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // AI integration is outside this upload-recovery test.
    @MockitoBean
    private AiJobService aiJobService;


    // =========================================================
    // DISTRIBUTION DEPENDENCY
    // =========================================================

    /*
     * UploadCompletionService delegates physical distribution to
     * DistributedChunkStorageService.
     *
     * The purpose here is to test recovery followed by successful
     * completion, not repeat the storage-node replication tests.
     */
    private final DistributedChunkStorageService
            distributedChunkStorageService =
            mock(DistributedChunkStorageService.class);

    private final StoreAppMetrics metrics =
            mock(StoreAppMetrics.class);


    // =========================================================
    // COMPLETION SERVICE
    // =========================================================

    private UploadCompletionService completionService;


    // =========================================================
    // DATABASE AND FILESYSTEM CONFIGURATION
    // =========================================================

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {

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

        // Use isolated filesystem directories.
        registry.add(
                "storeapp.storage.root",
                () -> OBJECTS_ROOT.toString()
        );

        registry.add(
                "storeapp.storage.upload-root",
                () -> UPLOADS_ROOT.toString()
        );

        // Configure the actual upload-session service.
        registry.add(
                "storeapp.upload.chunk-size",
                () -> CHUNK_SIZE
        );

        registry.add(
                "storeapp.upload.session-ttl-hours",
                () -> 24
        );

        registry.add(
                "storeapp.upload.completion-lease-minutes",
                () -> 30
        );

        registry.add(
                "storeapp.upload.max-image-size-bytes",
                () -> 64
        );
    }


    // =========================================================
    // TEST INITIALIZATION
    // =========================================================

    @Autowired
    void initializeCompletionService() {

        /*
         * Construct the real completion service using:
         *
         * - Actual UploadSessionService
         * - Actual PostgreSQL repositories
         * - Actual filesystem part storage
         * - Mocked physical distribution
         * - Mocked metrics
         */
        completionService = new UploadCompletionService(
                sessionService,
                objectRepository,
                partRepository,
                partStorageService,
                distributedChunkStorageService,
                metrics
        );
    }


    // =========================================================
    // MAIN TEST
    // =========================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldCompleteUploadAfterInterruptedCompletionIsRecovered()
            throws Exception {

        // -----------------------------------------------------
        // 1. CREATE A REAL USER
        // -----------------------------------------------------

        UUID ownerId = UUID.randomUUID();

        insertUser(ownerId);


        // -----------------------------------------------------
        // 2. CREATE THE OBJECT AND UPLOAD SESSION
        // -----------------------------------------------------

        StoredObject object = new StoredObject(
                "recovered-upload.bin",
                CONTENT_TYPE,
                ORIGINAL_CONTENT.length,
                ownerId,
                StorageMode.DISTRIBUTED
        );

        object = objectRepository.saveAndFlush(object);

        UUID objectId = object.getId();

        UploadSession session = new UploadSession(
                objectId,
                CHUNK_SIZE,
                1,
                Instant.now().plus(Duration.ofHours(1))
        );

        // Simulate a coordinator crash during completion.
        session.markCompleting(
                UUID.randomUUID(),
                Instant.now().minus(Duration.ofMinutes(5))
        );

        session = sessionRepository.saveAndFlush(session);

        UUID uploadId = session.getId();


        // -----------------------------------------------------
        // 3. STORE THE ORIGINAL UPLOADED PART
        // -----------------------------------------------------

        /*
         * Store the actual part file.
         *
         * PartStorageService calculates its size and SHA-256 checksum.
         */
        StoredPart storedPart;

        try (InputStream input =
                     new ByteArrayInputStream(ORIGINAL_CONTENT)) {

            storedPart = partStorageService.storePart(
                    uploadId,
                    1,
                    input
            );
        }

        // Persist the corresponding PostgreSQL part metadata.
        partRepository.saveAndFlush(
                new UploadPart(
                        uploadId,
                        1,
                        storedPart.sizeBytes(),
                        storedPart.checksumSha256()
                )
        );


        // -----------------------------------------------------
        // 4. CREATE AN INCOMPLETE FINAL OBJECT
        // -----------------------------------------------------

        /*
         * This represents a coordinator that stopped while writing
         * the reconstructed final object.
         */
        try (InputStream input = new ByteArrayInputStream(
                "incomplete-final-object".getBytes(StandardCharsets.UTF_8)
        )) {

            storageService.store(objectId, input);
        }

        assertTrue(
                Files.exists(objectPath(objectId)),
                "The simulated incomplete final object should exist."
        );

        assertEquals(
                Set.of(1),
                partStorageService.listStoredPartNumbers(uploadId)
        );


        // -----------------------------------------------------
        // 5. RECOVER THE INTERRUPTED COMPLETION
        // -----------------------------------------------------

        boolean recovered = recoveryService.recoverExpiredCompletion(
                uploadId,
                Instant.now()
        );

        assertTrue(
                recovered,
                "The expired completion should be recovered."
        );


        // -----------------------------------------------------
        // 6. VERIFY RECOVERY PRESERVED THE ORIGINAL PART
        // -----------------------------------------------------

        UploadSession recoveredSession =
                sessionRepository.findById(uploadId).orElseThrow();

        assertEquals(
                UploadStatus.IN_PROGRESS,
                recoveredSession.getStatus()
        );

        assertNull(
                recoveredSession.getCompletionLeaseUntil()
        );

        // Recovery must also revoke the previous coordinator's ownership token.
        assertNull(recoveredSession.getCompletionLeaseToken());

        assertFalse(
                Files.exists(objectPath(objectId)),
                "The incomplete final object must be removed."
        );

        assertEquals(
                Set.of(1),
                partStorageService.listStoredPartNumbers(uploadId),
                "The original upload part must survive recovery."
        );


        // -----------------------------------------------------
        // 7. RETRY COMPLETION
        // -----------------------------------------------------

        UploadCompletionResult completionResult =
                completionService.complete(uploadId, ownerId);

        assertTrue(
                completionResult.newlyCompleted(),
                "The retry should successfully complete the upload."
        );

        assertEquals(
                objectId,
                completionResult.object().getId()
        );


        // -----------------------------------------------------
        // 8. VERIFY THE FINAL DATABASE STATE
        // -----------------------------------------------------

        StoredObject completedObject =
                objectRepository.findById(objectId).orElseThrow();

        UploadSession completedSession =
                sessionRepository.findById(uploadId).orElseThrow();

        assertEquals(
                ObjectStatus.ACTIVE,
                completedObject.getStatus()
        );

        assertEquals(
                UploadStatus.COMPLETED,
                completedSession.getStatus()
        );

        assertEquals(
                expectedChecksum(),
                completedObject.getChecksumSha256(),
                "The completed object's checksum must match the original content."
        );


        // -----------------------------------------------------
        // 9. VERIFY PART DISTRIBUTION AND CLEANUP
        // -----------------------------------------------------

        verify(
                distributedChunkStorageService,
                times(1)
        ).distributeUploadedPart(
                org.mockito.ArgumentMatchers.eq(uploadId),
                org.mockito.ArgumentMatchers.any(UUID.class),
                org.mockito.ArgumentMatchers.eq(1)
        );

        assertEquals(
                Set.of(),
                partStorageService.listStoredPartNumbers(uploadId),
                "Temporary uploaded part files should be removed after completion."
        );


        // -----------------------------------------------------
        // 10. VERIFY COMPLETION IS IDEMPOTENT
        // -----------------------------------------------------

        UploadCompletionResult repeatedResult =
                completionService.complete(uploadId, ownerId);

        assertFalse(
                repeatedResult.newlyCompleted(),
                "A repeated completion request must return the existing object."
        );

        assertEquals(
                objectId,
                repeatedResult.object().getId()
        );

        // Distribution must not happen a second time.
        verify(
                distributedChunkStorageService,
                times(1)
        ).distributeUploadedPart(
                org.mockito.ArgumentMatchers.eq(uploadId),
                org.mockito.ArgumentMatchers.any(UUID.class),
                org.mockito.ArgumentMatchers.eq(1)
        );

        System.out.println(
                "Upload recovery and completion retry passed. Object ID: "
                        + objectId
        );
    }


    // =========================================================
    // USER FIXTURE
    // =========================================================

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldCompleteMultipartCsvWithInvalidTiffOffset()
            throws Exception {

        // Create a real user.
        UUID ownerId = UUID.randomUUID();
        insertUser(ownerId);

        // Create a CSV payload larger than the test image-size limit.
        long fileSizeBytes = 65L;

        byte[] csvContent = new byte[(int) fileSizeBytes];

        /*
         * The first eight bytes resemble a little-endian TIFF header.
         *
         * Bytes 4-7 are interpreted as an IFD offset of
         * 743001410 bytes, which is outside this 65-byte file.
         */
        byte[] tiffLikePrefix = {
                0x49, 0x49, 0x2A, 0x00,
                'B', 'M', 'I', ','
        };

        System.arraycopy(
                tiffLikePrefix,
                0,
                csvContent,
                0,
                tiffLikePrefix.length
        );

        byte[] csvText = "account,total\n123,456\n"
                .getBytes(StandardCharsets.UTF_8);

        System.arraycopy(
                csvText,
                0,
                csvContent,
                tiffLikePrefix.length,
                csvText.length
        );

        // Create the uploading object.
        StoredObject object = new StoredObject(
                "report.csv",
                "text/csv",
                fileSizeBytes,
                ownerId,
                StorageMode.DISTRIBUTED
        );

        object = objectRepository.saveAndFlush(object);

        UUID objectId = object.getId();

        // Create a one-part upload session.
        UploadSession session = new UploadSession(
                objectId,
                CHUNK_SIZE,
                1,
                Instant.now().plus(Duration.ofHours(1))
        );

        session = sessionRepository.saveAndFlush(session);

        UUID uploadId = session.getId();

        // Store the actual uploaded part.
        StoredPart storedPart;

        try (InputStream input =
                     new ByteArrayInputStream(csvContent)) {

            storedPart = partStorageService.storePart(
                    uploadId,
                    1,
                    input
            );
        }

        partRepository.saveAndFlush(
                new UploadPart(
                        uploadId,
                        1,
                        storedPart.sizeBytes(),
                        storedPart.checksumSha256()
                )
        );

        // Complete the multipart upload.
        UploadCompletionResult result =
                completionService.complete(uploadId, ownerId);

        assertTrue(
                result.newlyCompleted(),
                "The CSV upload should complete successfully."
        );

        StoredObject completedObject =
                objectRepository.findById(objectId).orElseThrow();

        UploadSession completedSession =
                sessionRepository.findById(uploadId).orElseThrow();

        assertEquals(
                ObjectStatus.ACTIVE,
                completedObject.getStatus()
        );

        assertEquals(
                UploadStatus.COMPLETED,
                completedSession.getStatus()
        );

        System.out.println(
                "Multipart CSV with invalid TIFF offset completed successfully."
        );
    }

    private void insertUser(UUID ownerId) {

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
                "upload-retry-" + ownerId + "@example.test",
                "integration-test-password-hash"
        );
    }


    // =========================================================
    // CHECKSUM HELPER
    // =========================================================

    private String expectedChecksum() throws Exception {

        MessageDigest digest = MessageDigest.getInstance("SHA-256");

        return HexFormat.of().formatHex(
                digest.digest(ORIGINAL_CONTENT)
        );
    }


    // =========================================================
    // FILESYSTEM HELPER
    // =========================================================

    private Path objectPath(UUID objectId) {

        return OBJECTS_ROOT.resolve(objectId.toString());
    }


    // =========================================================
    // TEMPORARY DIRECTORY MANAGEMENT
    // =========================================================

    private static Path createTemporaryRoot() {

        try {

            return Files.createTempDirectory(
                    "storeapp-upload-completion-retry-"
            );

        } catch (IOException exception) {

            throw new ExceptionInInitializerError(exception);
        }
    }


    @AfterAll
    static void cleanupTemporaryFiles() throws IOException {

        if (!Files.exists(TEST_ROOT)) {
            return;
        }

        try (Stream<Path> paths = Files.walk(TEST_ROOT)) {

            for (Path path : paths
                    .sorted(Comparator.reverseOrder())
                    .toList()) {

                Files.deleteIfExists(path);
            }
        }
    }
}
