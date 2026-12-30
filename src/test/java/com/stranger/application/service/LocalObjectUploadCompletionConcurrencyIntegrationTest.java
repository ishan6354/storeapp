package com.stranger.application.service;

import com.stranger.application.ai.service.AiJobService;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.storage.LocalObjectStorageService;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
@Import({
        LocalObjectUploadCompletionService.class,
        AbandonedLocalUploadRecoveryService.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LocalObjectUploadCompletionConcurrencyIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");

    private static final String CHECKSUM = "a".repeat(64);

    private static final byte[] CONTENT = {
            10, 20, 30, 40, 50, 60
    };

    @Autowired
    private LocalObjectUploadCompletionService uploadCompletionService;

    @Autowired
    private AbandonedLocalUploadRecoveryService recoveryService;

    @Autowired
    private StoredObjectRepository objectRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private LocalObjectStorageService storageService;

    @MockitoBean
    private AiJobService aiJobService;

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

    @Test
    @Timeout(value = 40, unit = TimeUnit.SECONDS)
    void shouldProtectActiveUploadFromConcurrentRecovery()
            throws Exception {

        UUID ownerId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();

        CountDownLatch storageWriteStarted = new CountDownLatch(1);
        CountDownLatch allowStorageWriteToFinish = new CountDownLatch(1);

        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {

            insertUser(ownerId);
            insertStaleLocalUpload(objectId, ownerId);

            /*
             * Simulate a real storage write that pauses after
             * the upload-completion transaction has acquired
             * its PostgreSQL row lock.
             */
            doAnswer(invocation -> {

                UUID requestedObjectId = invocation.getArgument(0);
                InputStream input = invocation.getArgument(1);

                assertEquals(objectId, requestedObjectId);

                storageWriteStarted.countDown();

                if (!allowStorageWriteToFinish.await(15, TimeUnit.SECONDS)) {
                    throw new IOException("Timed out waiting to finish test upload.");
                }

                input.readAllBytes();

                return CHECKSUM;

            }).when(storageService).store(
                    eq(objectId),
                    any(InputStream.class)
            );

            /*
             * Simulate the existing activation operation.
             *
             * It executes on the upload thread and therefore
             * joins the upload-completion transaction.
             */
            when(aiJobService.activateLocalUploadAndQueueImageAnalysis(
                    eq(ownerId),
                    eq(objectId),
                    eq(CHECKSUM)
            )).thenAnswer(invocation -> {

                StoredObject object = objectRepository
                        .findForUploadCompletion(objectId)
                        .orElseThrow();

                object.markActive(CHECKSUM);

                return objectRepository.saveAndFlush(object);
            });

            // -------------------------------------------------
            // STEP 1: Start the actual transactional upload.
            // -------------------------------------------------

            Future<StoredObject> uploadFuture = executor.submit(() ->
                    uploadCompletionService.storeAndActivate(
                            ownerId,
                            objectId,
                            new ByteArrayInputStream(CONTENT)
                    )
            );

            assertTrue(
                    storageWriteStarted.await(10, TimeUnit.SECONDS),
                    "The upload should reach the physical storage operation."
            );

            // -------------------------------------------------
            // STEP 2: Run recovery through another transaction.
            // -------------------------------------------------

            Instant cutoff = Instant.now().minusSeconds(1800);

            Future<List<UUID>> recoveryFuture = executor.submit(() ->
                    recoveryService.claimStaleLocalUploads(
                            cutoff,
                            50
                    )
            );

            List<UUID> claimed = recoveryFuture.get(
                    5,
                    TimeUnit.SECONDS
            );

            assertTrue(
                    claimed.isEmpty(),
                    "Recovery must skip an object whose upload transaction holds its row lock."
            );

            assertEquals(
                    "UPLOADING",
                    getStatus(objectId)
            );

            // -------------------------------------------------
            // STEP 3: Allow the actual upload to finish.
            // -------------------------------------------------

            allowStorageWriteToFinish.countDown();

            StoredObject completedObject = uploadFuture.get(
                    10,
                    TimeUnit.SECONDS
            );

            assertNotNull(completedObject);

            assertEquals(
                    "ACTIVE",
                    getStatus(objectId),
                    "The completed upload must become ACTIVE."
            );

            verify(storageService).store(
                    eq(objectId),
                    any(InputStream.class)
            );

            verify(aiJobService).activateLocalUploadAndQueueImageAnalysis(
                    ownerId,
                    objectId,
                    CHECKSUM
            );

            // -------------------------------------------------
            // STEP 4: Confirm recovery still ignores the ACTIVE object.
            // -------------------------------------------------

            List<UUID> afterCompletion =
                    recoveryService.claimStaleLocalUploads(
                            cutoff,
                            50
                    );

            assertTrue(
                    afterCompletion.isEmpty(),
                    "A successfully completed upload must never be reclaimed."
            );

        } finally {

            /*
             * Always release the blocked upload thread,
             * even if an assertion fails.
             */
            allowStorageWriteToFinish.countDown();

            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);

            jdbcTemplate.update(
                    "DELETE FROM objects WHERE id = ?",
                    objectId
            );

            jdbcTemplate.update(
                    "DELETE FROM users WHERE id = ?",
                    ownerId
            );
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void shouldAllowRecoveryAfterUploadTransactionFails()
            throws Exception {

        UUID ownerId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();

        Path temporaryRoot = Files.createTempDirectory(
                "storeapp-upload-crash-test-"
        );

        Path partialFile = temporaryRoot.resolve(
                objectId.toString()
        );

        try {

            insertUser(ownerId);
            insertStaleLocalUpload(objectId, ownerId);

            /*
             * Simulate a coordinator failure after a partial
             * physical file has already been written.
             *
             * The exception causes the upload transaction to roll back.
             */
            doAnswer(invocation -> {

                Files.write(
                        partialFile,
                        new byte[]{10, 20, 30, 40}
                );

                throw new IOException(
                        "Simulated coordinator failure during upload."
                );

            }).when(storageService).store(
                    eq(objectId),
                    any(InputStream.class)
            );

            assertThrows(
                    IOException.class,
                    () -> uploadCompletionService.storeAndActivate(
                            ownerId,
                            objectId,
                            new ByteArrayInputStream(CONTENT)
                    )
            );

            // The simulated failure left a partial physical file.
            assertTrue(Files.exists(partialFile));

            /*
             * The database transaction has rolled back.
             * The object must remain UPLOADING for recovery.
             */
            assertEquals(
                    "UPLOADING",
                    getStatus(objectId)
            );

            /*
             * A subsequent recovery transaction must be able
             * to acquire the row after the failed transaction
             * releases its PostgreSQL lock.
             */
            List<UUID> claimed =
                    recoveryService.claimStaleLocalUploads(
                            Instant.now().minusSeconds(1800),
                            50
                    );

            assertEquals(
                    List.of(objectId),
                    claimed
            );

            assertEquals(
                    "DELETING",
                    getStatus(objectId)
            );

            verifyNoInteractions(aiJobService);

        } finally {

            Files.deleteIfExists(partialFile);
            Files.deleteIfExists(temporaryRoot);

            jdbcTemplate.update(
                    "DELETE FROM objects WHERE id = ?",
                    objectId
            );

            jdbcTemplate.update(
                    "DELETE FROM users WHERE id = ?",
                    ownerId
            );
        }
    }
    private void insertUser(UUID ownerId) {

        jdbcTemplate.update(
                """
                INSERT INTO users (
                    id,
                    email,
                    password_hash
                )
                VALUES (?, ?, ?)
                """,
                ownerId,
                "upload-lock-" + ownerId + "@example.test",
                "integration-test-password-hash"
        );
    }

    private void insertStaleLocalUpload(
            UUID objectId,
            UUID ownerId
    ) {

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
                    ?, ?, ?, ?, 'UPLOADING',
                    CURRENT_TIMESTAMP - INTERVAL '2 hours',
                    CURRENT_TIMESTAMP,
                    'LOCAL'
                )
                """,
                objectId,
                ownerId,
                "concurrent-upload-test.bin",
                CONTENT.length
        );
    }

    private String getStatus(UUID objectId) {

        return jdbcTemplate.queryForObject(
                "SELECT status FROM objects WHERE id = ?",
                String.class,
                objectId
        );
    }
}