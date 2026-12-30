package com.stranger.application.service;

import com.stranger.application.ai.rag.service.RagObjectDeletionService;
import com.stranger.application.ai.service.AiJobService;
import com.stranger.application.cache.ObjectMetadataCacheService;
import com.stranger.application.metrics.StoreAppMetrics;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.storage.LocalObjectStorageService;
import com.stranger.application.worker.ObjectDeletionRecoveryWorker;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
@Import({
        ObjectDeletionCoordinatorService.class,
        AbandonedLocalUploadRecoveryService.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AbandonedLocalUploadFilesystemRecoveryIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");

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

    @Autowired
    private StoredObjectRepository objectRepository;

    @Autowired
    private ObjectDeletionCoordinatorService deletionCoordinatorService;

    @Autowired
    private AbandonedLocalUploadRecoveryService uploadRecoveryService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private RagObjectDeletionService ragObjectDeletionService;

    private Path storageRoot;

    private LocalObjectStorageService localStorageService;

    private DeletionLeaseHeartbeatService heartbeatService;

    private ObjectDeletionRecoveryWorker deletionRecoveryWorker;

    private UUID ownerId;

    private UUID abandonedObjectId;

    private UUID unrelatedObjectId;

    @BeforeEach
    void setUp() throws IOException {

        storageRoot = Files.createTempDirectory(
                "storeapp-local-upload-recovery-"
        );

        localStorageService =
                new LocalObjectStorageService(storageRoot.toString());

        heartbeatService =
                new DeletionLeaseHeartbeatService(
                        deletionCoordinatorService
                );

        ReflectionTestUtils.setField(
                heartbeatService,
                "renewalIntervalSeconds",
                3600L
        );

        when(ragObjectDeletionService.prepareForObjectDeletion(
                any(UUID.class),
                any(UUID.class)
        )).thenReturn(true);

        when(ragObjectDeletionService.deleteManifestsAfterCleanup(
                any(UUID.class),
                any(UUID.class)
        )).thenReturn(true);

        /*
         * Use real PostgreSQL, local filesystem storage,
         * deletion coordinator and deletion heartbeat.
         *
         * Distributed storage and unrelated services are mocked
         * because this test concerns LOCAL object recovery.
         */
        ObjectService objectService = new ObjectService(
                objectRepository,
                localStorageService,
                mock(DistributedObjectDownloadService.class),
                mock(ObjectMetadataCacheService.class),
                mock(ChunkAvailabilityService.class),
                mock(DistributedObjectDeletionService.class),
                deletionCoordinatorService,
                heartbeatService,
                mock(StoreAppMetrics.class),
                ragObjectDeletionService,
                new UploadSizeValidator(1073741824L),
                mock(AiJobService.class),
                mock(LocalObjectUploadCompletionService.class)
        );

        deletionRecoveryWorker =
                new ObjectDeletionRecoveryWorker(
                        objectRepository,
                        objectService
                );

        ReflectionTestUtils.setField(
                deletionRecoveryWorker,
                "batchSize",
                10
        );
    }

    @AfterEach
    void tearDown() throws IOException {

        if (heartbeatService != null) {
            heartbeatService.shutdown();
        }

        if (abandonedObjectId != null) {
            jdbcTemplate.update(
                    "DELETE FROM objects WHERE id = ?",
                    abandonedObjectId
            );
        }

        if (unrelatedObjectId != null) {
            jdbcTemplate.update(
                    "DELETE FROM objects WHERE id = ?",
                    unrelatedObjectId
            );
        }

        if (ownerId != null) {
            jdbcTemplate.update(
                    "DELETE FROM users WHERE id = ?",
                    ownerId
            );
        }

        if (storageRoot != null) {

            if (abandonedObjectId != null) {
                Files.deleteIfExists(
                        storageRoot.resolve(abandonedObjectId.toString())
                );
            }

            if (unrelatedObjectId != null) {
                Files.deleteIfExists(
                        storageRoot.resolve(unrelatedObjectId.toString())
                );
            }

            Files.deleteIfExists(storageRoot);
        }
    }

    @Test
    @Timeout(value = 30, unit = java.util.concurrent.TimeUnit.SECONDS)
    void shouldDeleteAbandonedLocalUploadAndPreserveUnrelatedObject()
            throws Exception {

        ownerId = UUID.randomUUID();
        abandonedObjectId = UUID.randomUUID();
        unrelatedObjectId = UUID.randomUUID();

        insertUser(ownerId);

        insertLocalObject(
                abandonedObjectId,
                "UPLOADING",
                true
        );

        insertLocalObject(
                unrelatedObjectId,
                "ACTIVE",
                true
        );

        Path abandonedFile =
                storageRoot.resolve(abandonedObjectId.toString());

        Path unrelatedFile =
                storageRoot.resolve(unrelatedObjectId.toString());

        byte[] partialContent = {
                10, 20, 30, 40, 50
        };

        byte[] unrelatedContent = {
                1, 2, 3, 4, 5, 6
        };

        Files.write(abandonedFile, partialContent);
        Files.write(unrelatedFile, unrelatedContent);

        assertTrue(Files.exists(abandonedFile));
        assertTrue(Files.exists(unrelatedFile));

        assertEquals("UPLOADING", findStatus(abandonedObjectId));

        // -----------------------------------------------------
        // STEP 1: Claim the stale upload.
        // -----------------------------------------------------

        List<UUID> claimed =
                uploadRecoveryService.claimStaleLocalUploads(
                        Instant.now().minus(Duration.ofMinutes(30)),
                        10
                );

        assertEquals(
                List.of(abandonedObjectId),
                claimed
        );

        assertEquals(
                "DELETING",
                findStatus(abandonedObjectId)
        );

        // The physical file must still exist before deletion recovery.
        assertTrue(Files.exists(abandonedFile));

        // -----------------------------------------------------
        // STEP 2: Execute the existing deletion recovery worker.
        // -----------------------------------------------------

        deletionRecoveryWorker.recoverAbandonedDeletions();

        // -----------------------------------------------------
        // STEP 3: Verify physical cleanup.
        // -----------------------------------------------------

        assertFalse(
                Files.exists(abandonedFile),
                "The abandoned partial upload must be physically deleted."
        );

        assertTrue(
                Files.exists(unrelatedFile),
                "The unrelated ACTIVE object's file must remain untouched."
        );

        assertArrayEquals(
                unrelatedContent,
                Files.readAllBytes(unrelatedFile)
        );

        // -----------------------------------------------------
        // STEP 4: Verify PostgreSQL metadata cleanup.
        // -----------------------------------------------------

        assertEquals(
                0,
                countObject(abandonedObjectId),
                "Abandoned upload metadata must be permanently removed."
        );

        assertEquals(
                1,
                countObject(unrelatedObjectId),
                "The unrelated object metadata must remain."
        );

        assertEquals(
                "ACTIVE",
                findStatus(unrelatedObjectId)
        );
    }

    private void insertUser(UUID id) {

        jdbcTemplate.update(
                """
                INSERT INTO users (
                    id,
                    email,
                    password_hash
                )
                VALUES (?, ?, ?)
                """,
                id,
                "local-recovery-" + id + "@example.test",
                "integration-test-password-hash"
        );
    }

    private void insertLocalObject(
            UUID objectId,
            String status,
            boolean stale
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
                    ?, ?, ?, ?, ?,
                    CASE
                        WHEN ? THEN
                            CURRENT_TIMESTAMP - INTERVAL '2 hours'
                        ELSE CURRENT_TIMESTAMP
                    END,
                    CURRENT_TIMESTAMP,
                    'LOCAL'
                )
                """,
                objectId,
                ownerId,
                "local-recovery-test.bin",
                100L,
                status,
                stale
        );
    }

    private String findStatus(UUID objectId) {

        return jdbcTemplate.queryForObject(
                "SELECT status FROM objects WHERE id = ?",
                String.class,
                objectId
        );
    }

    private int countObject(UUID objectId) {

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM objects WHERE id = ?",
                Integer.class,
                objectId
        );

        return count == null ? 0 : count;
    }
}