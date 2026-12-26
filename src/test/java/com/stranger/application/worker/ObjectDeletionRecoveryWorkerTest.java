package com.stranger.application.worker;

import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.service.ObjectService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;


/**
 * Tests the background worker responsible for recovering
 * abandoned object deletions.
 *
 * The repository and ObjectService are mocked because
 * this test focuses on the worker's scheduling and
 * failure-isolation responsibilities.
 */
@ExtendWith(MockitoExtension.class)
class ObjectDeletionRecoveryWorkerTest {

    @Mock
    private StoredObjectRepository objectRepository;

    @Mock
    private ObjectService objectService;


    private ObjectDeletionRecoveryWorker worker;


    // Default batch size used by the production configuration.
    private static final int BATCH_SIZE = 50;


    @BeforeEach
    void setUp() {

        // Construct the worker with its mocked dependencies.
        worker = new ObjectDeletionRecoveryWorker(
                objectRepository,
                objectService
        );

        /*
         * Spring normally injects this value using @Value.
         *
         * Because this is a unit test without a Spring application
         * context, we set the field explicitly.
         */
        ReflectionTestUtils.setField(
                worker,
                "batchSize",
                BATCH_SIZE
        );
    }


    // ============================================================
    // 1. INVALID BATCH SIZE
    // ============================================================

    @Test
    void shouldSkipRecoveryWhenBatchSizeIsInvalid() {

        // Simulate invalid application configuration.
        ReflectionTestUtils.setField(
                worker,
                "batchSize",
                0
        );

        // Execute recovery.
        worker.recoverAbandonedDeletions();

        /*
         * An invalid batch size must prevent database access.
         *
         * Neither the repository nor the deletion service
         * should be contacted.
         */
        verifyNoInteractions(
                objectRepository,
                objectService
        );
    }


    // ============================================================
    // 2. NO EXPIRED DELETION CANDIDATES
    // ============================================================

    @Test
    void shouldDoNothingWhenNoDeletionCandidatesExist() {

        // PostgreSQL reports that no objects require recovery.
        when(objectRepository.findExpiredDeletionCandidates(BATCH_SIZE))
                .thenReturn(List.of());

        // Execute recovery.
        worker.recoverAbandonedDeletions();

        // Verify that the repository was queried.
        verify(objectRepository)
                .findExpiredDeletionCandidates(BATCH_SIZE);

        // No physical deletion should be attempted.
        verifyNoInteractions(objectService);
    }


    // ============================================================
    // 3. PROCESS ALL DELETION CANDIDATES
    // ============================================================

    @Test
    void shouldProcessEveryDeletionCandidate() throws IOException {

        UUID firstObjectId = UUID.randomUUID();
        UUID secondObjectId = UUID.randomUUID();
        UUID thirdObjectId = UUID.randomUUID();

        List<UUID> candidates = List.of(
                firstObjectId,
                secondObjectId,
                thirdObjectId
        );

        // Simulate PostgreSQL returning three abandoned deletions.
        when(objectRepository.findExpiredDeletionCandidates(BATCH_SIZE))
                .thenReturn(candidates);

        // Execute the recovery worker.
        worker.recoverAbandonedDeletions();

        /*
         * Every candidate must be passed to the normal
         * object-deletion recovery workflow.
         */
        verify(objectService).deleteForRecovery(firstObjectId);
        verify(objectService).deleteForRecovery(secondObjectId);
        verify(objectService).deleteForRecovery(thirdObjectId);

        // Exactly three deletion attempts should occur.
        verify(objectService, times(3))
                .deleteForRecovery(any(UUID.class));
    }


    // ============================================================
    // 4. CONTINUE AFTER DELETION FAILURES
    // ============================================================

    @Test
    void shouldContinueProcessingAfterIOException() throws IOException {

        UUID firstObjectId = UUID.randomUUID();
        UUID secondObjectId = UUID.randomUUID();

        when(objectRepository.findExpiredDeletionCandidates(BATCH_SIZE))
                .thenReturn(List.of(
                        firstObjectId,
                        secondObjectId
                ));

        /*
         * Simulate physical deletion failing for the first object.
         *
         * The second object should still be processed.
         */
        doThrow(new IOException("Storage node unavailable."))
                .when(objectService)
                .deleteForRecovery(firstObjectId);

        // Execute recovery.
        assertDoesNotThrow(
                () -> worker.recoverAbandonedDeletions()
        );

        // Both candidates must receive deletion attempts.
        verify(objectService).deleteForRecovery(firstObjectId);
        verify(objectService).deleteForRecovery(secondObjectId);
    }


    // ============================================================
    // 5. CONTINUE AFTER RUNTIME EXCEPTIONS
    // ============================================================

    @Test
    void shouldContinueProcessingAfterRuntimeException()
            throws IOException {

        UUID firstObjectId = UUID.randomUUID();
        UUID secondObjectId = UUID.randomUUID();
        UUID thirdObjectId = UUID.randomUUID();

        when(objectRepository.findExpiredDeletionCandidates(BATCH_SIZE))
                .thenReturn(List.of(
                        firstObjectId,
                        secondObjectId,
                        thirdObjectId
                ));

        /*
         * Simulate two different failures.
         *
         * First object:
         * Physical deletion encounters an IOException.
         *
         * Second object:
         * The deletion workflow encounters a runtime exception.
         *
         * Third object:
         * Deletion should still be attempted.
         */
        doThrow(new IOException("Storage communication failed."))
                .when(objectService)
                .deleteForRecovery(firstObjectId);

        doThrow(new IllegalStateException("Deletion state conflict."))
                .when(objectService)
                .deleteForRecovery(secondObjectId);


        // The worker must isolate both failures.
        assertDoesNotThrow(
                () -> worker.recoverAbandonedDeletions()
        );


        // Verify that processing reached the third object.
        verify(objectService).deleteForRecovery(firstObjectId);
        verify(objectService).deleteForRecovery(secondObjectId);
        verify(objectService).deleteForRecovery(thirdObjectId);

        verify(objectService, times(3))
                .deleteForRecovery(any(UUID.class));
    }
}