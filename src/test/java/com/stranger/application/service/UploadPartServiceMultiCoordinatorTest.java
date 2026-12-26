package com.stranger.application.service;

import com.stranger.application.domain.StoredObject;
import com.stranger.application.domain.UploadPart;
import com.stranger.application.domain.UploadPartId;
import com.stranger.application.domain.UploadSession;

import com.stranger.application.exception.ObjectStateConflictException;

import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadPartLockRepository;
import com.stranger.application.repository.UploadPartRepository;

import com.stranger.application.storage.PartStorageService;

import com.stranger.application.websocket.event.UploadProgressApplicationEvent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.InputStream;
import java.nio.file.Path;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Tests the actual upload-part service workflow using two
 * independent coordinator service instances.
 *
 * Both coordinators share:
 * - PostgreSQL advisory locking.
 * - Uploaded-part metadata.
 * - The physical upload-part directory.
 *
 * They have separate service and storage-service instances.
 */
@Testcontainers
class UploadPartServiceMultiCoordinatorTest {

    private static final UUID UPLOAD_ID = UUID.randomUUID();

    private static final UUID OBJECT_ID = UUID.randomUUID();

    private static final UUID OWNER_ID = UUID.randomUUID();

    private static final int PART_NUMBER = 1;

    private static final int TOTAL_PARTS = 1;

    private static final byte[] CONTENT_ONE =
            "alpha".getBytes();

    private static final byte[] CONTENT_TWO =
            "bravo".getBytes();

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer("postgres:16-alpine")
                    .withDatabaseName("storeapp_test")
                    .withUsername("test")
                    .withPassword("test");

    @TempDir
    Path temporaryDirectory;

    @Test
    void shouldPreventConflictingPartUploadsAcrossTwoCoordinators()
            throws Exception {

        // =====================================================
        // STEP 1: Configure the shared PostgreSQL database.
        // =====================================================

        DataSource dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(),
                POSTGRES.getPassword()
        );

        // Each coordinator receives its own transaction template.
        TransactionTemplate coordinatorOneTransaction =
                createTransactionTemplate(dataSource);

        TransactionTemplate coordinatorTwoTransaction =
                createTransactionTemplate(dataSource);

        // Each coordinator has its own JDBC template and lock repository.
        UploadPartLockRepository coordinatorOneLockRepository =
                new UploadPartLockRepository(
                        new JdbcTemplate(dataSource)
                );

        UploadPartLockRepository coordinatorTwoLockRepository =
                new UploadPartLockRepository(
                        new JdbcTemplate(dataSource)
                );

        // =====================================================
        // STEP 2: Configure the shared filesystem.
        // =====================================================

        Path sharedUploadDirectory =
                temporaryDirectory.resolve("shared-uploads");

        PartStorageService coordinatorOneStorage =
                new PartStorageService(
                        sharedUploadDirectory.toString()
                );

        PartStorageService coordinatorTwoStorage =
                new PartStorageService(
                        sharedUploadDirectory.toString()
                );

        // =====================================================
        // STEP 3: Configure the shared upload metadata.
        // =====================================================

        UploadSessionService sessionService =
                mock(UploadSessionService.class);

        UploadPartRepository partRepository =
                mock(UploadPartRepository.class);

        StoredObjectRepository objectRepository =
                mock(StoredObjectRepository.class);

        ApplicationEventPublisher eventPublisher =
                mock(ApplicationEventPublisher.class);

        UploadSession session = mock(UploadSession.class);

        StoredObject object = mock(StoredObject.class);

        when(sessionService.getActiveSessionForPartUpload(
                UPLOAD_ID,
                OWNER_ID
        )).thenReturn(session);

        when(session.getObjectId())
                .thenReturn(OBJECT_ID);

        when(session.getTotalParts())
                .thenReturn(TOTAL_PARTS);

        when(session.getChunkSize())
                .thenReturn((long) CONTENT_ONE.length);

        when(objectRepository.findById(OBJECT_ID))
                .thenReturn(Optional.of(object));

        when(object.getSizeBytes())
                .thenReturn((long) CONTENT_ONE.length);

        /*
         * Simulate one shared metadata repository.
         *
         * Both coordinator services see the same persisted-part map.
         * PostgreSQL advisory locking serializes access to this map.
         */
        ConcurrentHashMap<UploadPartId, UploadPart> storedParts =
                new ConcurrentHashMap<>();

        when(partRepository.findById(any(UploadPartId.class)))
                .thenAnswer(invocation -> {

                    UploadPartId partId = invocation.getArgument(0);

                    return Optional.ofNullable(
                            storedParts.get(partId)
                    );
                });

        when(partRepository.saveAndFlush(any(UploadPart.class)))
                .thenAnswer(invocation -> {

                    UploadPart part = invocation.getArgument(0);

                    UploadPart existing = storedParts.putIfAbsent(
                            part.getId(),
                            part
                    );

                    if (existing != null) {
                        throw new IllegalStateException(
                                "Duplicate upload-part metadata."
                        );
                    }

                    return part;
                });

        when(partRepository.countById_UploadId(UPLOAD_ID))
                .thenAnswer(invocation ->
                        storedParts.keySet()
                                .stream()
                                .filter(id ->
                                        id.getUploadId().equals(UPLOAD_ID)
                                )
                                .count()
                );

        // =====================================================
        // STEP 4: Construct two independent upload services.
        // =====================================================

        UploadPartService coordinatorOne =
                new UploadPartService(
                        sessionService,
                        partRepository,
                        objectRepository,
                        coordinatorOneStorage,
                        coordinatorOneLockRepository,
                        eventPublisher
                );

        UploadPartService coordinatorTwo =
                new UploadPartService(
                        sessionService,
                        partRepository,
                        objectRepository,
                        coordinatorTwoStorage,
                        coordinatorTwoLockRepository,
                        eventPublisher
                );

        // =====================================================
        // STEP 5: Start conflicting requests simultaneously.
        // =====================================================

        ExecutorService executor =
                Executors.newFixedThreadPool(2);

        CountDownLatch ready = new CountDownLatch(2);

        CountDownLatch start = new CountDownLatch(1);

        try {

            Future<Boolean> firstUpload = executor.submit(() ->
                    attemptUpload(
                            coordinatorOne,
                            coordinatorOneTransaction,
                            CONTENT_ONE,
                            ready,
                            start
                    )
            );

            Future<Boolean> secondUpload = executor.submit(() ->
                    attemptUpload(
                            coordinatorTwo,
                            coordinatorTwoTransaction,
                            CONTENT_TWO,
                            ready,
                            start
                    )
            );

            assertTrue(
                    ready.await(10, TimeUnit.SECONDS),
                    "Both coordinators should become ready."
            );

            // Release both requests at approximately the same time.
            start.countDown();

            boolean firstSucceeded =
                    firstUpload.get(20, TimeUnit.SECONDS);

            boolean secondSucceeded =
                    secondUpload.get(20, TimeUnit.SECONDS);

            // Exactly one coordinator must successfully create the part.
            assertNotEquals(
                    firstSucceeded,
                    secondSucceeded,
                    "Only one conflicting upload should succeed."
            );

            // =================================================
            // STEP 6: Verify shared database metadata.
            // =================================================

            assertEquals(
                    1,
                    storedParts.size(),
                    "Only one upload-part record should exist."
            );

            // The existing record must be visible through the shared map.
            assertTrue(
                    storedParts.containsKey(
                            new UploadPartId(UPLOAD_ID, PART_NUMBER)
                    )
            );

            // =================================================
            // STEP 7: Verify shared filesystem contents.
            // =================================================

            assertEquals(
                    Set.of(PART_NUMBER),
                    coordinatorOneStorage.listStoredPartNumbers(UPLOAD_ID)
            );

            assertEquals(
                    Set.of(PART_NUMBER),
                    coordinatorTwoStorage.listStoredPartNumbers(UPLOAD_ID)
            );

            try (InputStream input =
                         coordinatorTwoStorage
                                 .loadPart(UPLOAD_ID, PART_NUMBER)
                                 .getInputStream()) {

                byte[] storedContent = input.readAllBytes();

                // The file must contain the complete data from
                // whichever coordinator successfully uploaded first.
                assertTrue(
                        java.util.Arrays.equals(
                                CONTENT_ONE,
                                storedContent
                        ) || java.util.Arrays.equals(
                                CONTENT_TWO,
                                storedContent
                        )
                );
            }

            // One successful upload means one metadata-save event.
            verify(partRepository, times(1))
                    .saveAndFlush(any(UploadPart.class));

            verify(eventPublisher, times(1))
                    .publishEvent(
                            any(UploadProgressApplicationEvent.class)
                    );

        } finally {

            start.countDown();

            executor.shutdownNow();

            assertTrue(
                    executor.awaitTermination(5, TimeUnit.SECONDS),
                    "Test executor should terminate."
            );
        }
    }

    /**
     * Builds a transaction template for one coordinator.
     */
    private TransactionTemplate createTransactionTemplate(
            DataSource dataSource
    ) {

        return new TransactionTemplate(
                new DataSourceTransactionManager(dataSource)
        );
    }

    /**
     * Attempts to upload the same part through one coordinator.
     *
     * The explicit transaction template ensures that the PostgreSQL
     * advisory lock remains held until the database transaction finishes.
     *
     * @return true when the upload succeeds, false when conflicting
     *         content was correctly rejected
     */
    private boolean attemptUpload(
            UploadPartService coordinator,
            TransactionTemplate transactionTemplate,
            byte[] content,
            CountDownLatch ready,
            CountDownLatch start
    ) throws Exception {

        ready.countDown();

        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException(
                    "Timed out waiting to start the upload."
            );
        }

        try {

            transactionTemplate.execute(status -> {

                try {

                    coordinator.uploadPart(
                            UPLOAD_ID,
                            PART_NUMBER,
                            new MockMultipartFile(
                                    "file",
                                    "part.bin",
                                    "application/octet-stream",
                                    content
                            ),
                            null,
                            OWNER_ID
                    );

                    return null;

                } catch (java.io.IOException exception) {

                    throw new java.io.UncheckedIOException(exception);
                }
            });

            return true;

        } catch (ObjectStateConflictException exception) {

            // The other coordinator uploaded different content first.
            return false;
        }
    }
}