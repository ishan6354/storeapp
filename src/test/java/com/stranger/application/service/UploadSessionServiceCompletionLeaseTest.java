package com.stranger.application.service;

import com.stranger.application.ai.service.AiJobService;
import com.stranger.application.domain.*;
import com.stranger.application.exception.UploadCompletionLeaseLostException;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadPartRepository;
import com.stranger.application.repository.UploadSessionRepository;
import com.stranger.application.service.records.CompletionStartResult;
import com.stranger.application.storage.PartStorageService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.context.ApplicationEventPublisher;

import java.time.Instant;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests ownership fencing for distributed upload completion.
 *
 * Scenario:
 *
 * 1. Coordinator A acquires a completion lease.
 * 2. Its lease is recovered.
 * 3. Coordinator B acquires a new completion lease.
 * 4. Coordinator A attempts to modify B's completion.
 *
 * Every stale operation must be rejected.
 */
@ExtendWith(MockitoExtension.class)
class UploadSessionServiceCompletionLeaseTest {

    @Mock
    private StoredObjectRepository objectRepository;

    @Mock
    private UploadSessionRepository sessionRepository;

    @Mock
    private UploadPartRepository partRepository;

    @Mock
    private PartStorageService partStorageService;

    @Mock
    private ApplicationEventPublisher applicationEventPublisher;

    @Mock
    private AiJobService aiJobService;



    private UploadSessionService uploadSessionService;

    private UUID ownerId;

    private StoredObject object;

    private UploadSession session;

    private UUID uploadId;


    @BeforeEach
    void setUp() {

        ownerId = UUID.randomUUID();

        // Create an object that has not completed its upload yet.
        object = new StoredObject(
                "completion-test.png",
                "image/png",
                1024L,
                ownerId,
                StorageMode.DISTRIBUTED
        );

        // Create the associated upload session.
        session = new UploadSession(
                object.getId(),
                1024L,
                1,
                Instant.now().plus(Duration.ofHours(1))
        );

        uploadId = session.getId();

        // Return the same session whenever the service locks this upload.
        when(sessionRepository.findForCompletion(uploadId))
                .thenReturn(Optional.of(session));

        // Return the object only to its actual owner.
        when(objectRepository.findByIdAndOwnerId(
                object.getId(),
                ownerId
        )).thenReturn(Optional.of(object));

        // Simulate persistence by returning the modified entity.
        when(sessionRepository.saveAndFlush(any(UploadSession.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        uploadSessionService = new UploadSessionService(
                objectRepository,
                sessionRepository,
                partRepository,
                partStorageService,
                applicationEventPublisher,
                new UploadSizeValidator(1073741824L),
                1024L,
                24L,
                30L,
                aiJobService
        );
    }


    /**
     * Coordinator A starts completion.
     *
     * Recovery revokes A's lease and returns the session to IN_PROGRESS.
     *
     * Coordinator B then starts a new attempt and receives a different token.
     */
    private CompletionOwners startOwnerAThenRecoverAndStartOwnerB() {

        // Coordinator A acquires the first completion lease.
        CompletionStartResult firstAttempt =
                uploadSessionService.beginOrGetCompletion(
                        uploadId,
                        ownerId
                );

        UUID tokenA = firstAttempt.completionToken()
                .orElseThrow();

        // Simulate the state transition performed by UploadRecoveryService.
        // This clears A's token and expiration.
        session.markInProgress();

        // Coordinator B acquires a completely new completion lease.
        CompletionStartResult secondAttempt =
                uploadSessionService.beginOrGetCompletion(
                        uploadId,
                        ownerId
                );

        UUID tokenB = secondAttempt.completionToken()
                .orElseThrow();

        // Every new attempt must receive a unique token.
        assertNotEquals(tokenA, tokenB);

        // B must now be the persisted completion owner.
        assertEquals(tokenB, session.getCompletionLeaseToken());

        return new CompletionOwners(uploadId, tokenA, tokenB);
    }


    @Test
    void staleCoordinatorCannotRenewNewOwnersLease() {

        CompletionOwners owners =
                startOwnerAThenRecoverAndStartOwnerB();

        // Preserve B's expiration before A attempts renewal.
        Instant originalLeaseUntil = session.getCompletionLeaseUntil();

        // A must not renew B's lease.
        assertThrows(
                UploadCompletionLeaseLostException.class,
                () -> uploadSessionService.renewCompletionLease(
                        owners.uploadId(),
                        owners.tokenA()
                )
        );

        // B's lease must remain unchanged.
        assertEquals(
                originalLeaseUntil,
                session.getCompletionLeaseUntil()
        );

        assertCoordinatorBStillOwnsCompletion(owners);
    }


    @Test
    void staleCoordinatorCannotFinalizeNewOwnersUpload() {

        CompletionOwners owners =
                startOwnerAThenRecoverAndStartOwnerB();

        // A must not mark the object ACTIVE using its old token.
        assertThrows(
                UploadCompletionLeaseLostException.class,
                () -> uploadSessionService.finishDistributedCompletion(
                        owners.uploadId(),
                        owners.tokenA(),
                        "a".repeat(64)
                )
        );

        // The object must remain UPLOADING.
        assertEquals(
                ObjectStatus.UPLOADING,
                object.getStatus()
        );

        assertCoordinatorBStillOwnsCompletion(owners);
    }


    @Test
    void staleCoordinatorCannotResetNewOwnersCompletion() {

        CompletionOwners owners =
                startOwnerAThenRecoverAndStartOwnerB();

        // A must not reset B's completion attempt.
        assertThrows(
                UploadCompletionLeaseLostException.class,
                () -> uploadSessionService.resetCompletionAndPublishFailure(
                        owners.uploadId(),
                        owners.tokenA(),
                        "Stale coordinator failure."
                )
        );

        // The session must remain COMPLETING under B's token.
        assertCoordinatorBStillOwnsCompletion(owners);
    }

    @Test
    void successfulImageCompletionQueuesInternalAnalysis() {

        CompletionStartResult completion =
                uploadSessionService.beginOrGetCompletion(
                        uploadId,
                        ownerId
                );

        UUID completionToken = completion.completionToken()
                .orElseThrow();

        when(objectRepository.findForUploadCompletion(object.getId()))
                .thenReturn(Optional.of(object));

        StoredObject completedObject =
                uploadSessionService.finishDistributedCompletion(
                        uploadId,
                        completionToken,
                        "c".repeat(64)
                );

        assertEquals(ObjectStatus.ACTIVE, completedObject.getStatus());

        assertEquals(StorageMode.DISTRIBUTED, completedObject.getStorageMode());

        assertEquals("c".repeat(64), completedObject.getChecksumSha256());

        assertEquals(UploadStatus.COMPLETED, session.getStatus());

        verify(aiJobService).queueImageAnalysisForActiveObject(
                ownerId,
                object.getId()
        );
    }


    @Test
    void shouldPersistDetectedPdfMimeTypeDuringDistributedCompletion() {

        CompletionStartResult completion =
                uploadSessionService.beginOrGetCompletion(
                        uploadId,
                        ownerId
                );

        UUID completionToken = completion.completionToken()
                .orElseThrow();

        when(objectRepository.findForUploadCompletion(object.getId()))
                .thenReturn(Optional.of(object));

        StoredObject completedObject =
                uploadSessionService.finishDistributedCompletion(
                        uploadId,
                        completionToken,
                        "f".repeat(64),
                        "application/pdf"
                );

        assertEquals(ObjectStatus.ACTIVE, completedObject.getStatus());

        assertEquals(
                "application/pdf",
                completedObject.getContentType()
        );

        assertEquals(
                StorageMode.DISTRIBUTED,
                completedObject.getStorageMode()
        );

        assertEquals(UploadStatus.COMPLETED, session.getStatus());

        verify(objectRepository).saveAndFlush(object);

        verify(aiJobService).queueImageAnalysisForActiveObject(
                ownerId,
                object.getId()
        );
    }

    /**
     * Verifies that every rejected operation leaves B's ownership intact.
     */
    private void assertCoordinatorBStillOwnsCompletion(
            CompletionOwners owners
    ) {

        assertEquals(
                UploadStatus.COMPLETING,
                session.getStatus()
        );

        assertEquals(
                owners.tokenB(),
                session.getCompletionLeaseToken()
        );

        assertTrue(
                session.getCompletionLeaseUntil().isAfter(Instant.now())
        );
    }


    // Keeps the three ownership identifiers together for each test.
    private record CompletionOwners(
            UUID uploadId,
            UUID tokenA,
            UUID tokenB
    ) {
    }
}