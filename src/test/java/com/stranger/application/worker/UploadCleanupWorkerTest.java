package com.stranger.application.worker;

import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;
import com.stranger.application.repository.UploadSessionRepository;
import com.stranger.application.service.ObjectService;
import com.stranger.application.service.UploadCleanupService;
import com.stranger.application.service.UploadRecoveryService;
import com.stranger.application.service.UploadSessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UploadCleanupWorkerTest {

    @Mock
    private UploadSessionRepository sessionRepository;

    @Mock
    private UploadSessionService sessionService;

    @Mock
    private UploadRecoveryService uploadRecoveryService;

    @Mock
    private UploadCleanupService uploadCleanupService;

    @Mock
    private ObjectService objectService;

    private UploadCleanupWorker worker;

    @BeforeEach
    void setUp() {
        // Supply the retention periods explicitly because this is
        // a unit test and Spring's @Value injection is not active.
        worker = new UploadCleanupWorker(
                sessionRepository,
                sessionService,
                uploadRecoveryService,
                uploadCleanupService,
                objectService,
                7L,
                30L
        );
    }

    @Test
    void shouldDeleteObjectForAbortedUpload() throws Exception {

        UUID uploadId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();

        UploadSession session = mock(UploadSession.class);

        when(session.getId()).thenReturn(uploadId);
        when(session.getObjectId()).thenReturn(objectId);
        when(session.getStatus()).thenReturn(UploadStatus.ABORTED);

        // No sessions need expiration or retention-based purging.
        when(sessionRepository.findAllByStatusAndExpiresAtBefore(
                eq(UploadStatus.IN_PROGRESS),
                any()
        )).thenReturn(List.of());

        when(sessionRepository.findAllByStatusIn(
                anyList()
        )).thenReturn(List.of(session));

        when(sessionRepository.findAllByStatusInAndUpdatedAtBefore(
                anyList(),
                any()
        )).thenReturn(List.of());

        // Execute the cleanup cycle.
        worker.cleanup();

        // Temporary files and part metadata must be cleaned first.
        verify(uploadCleanupService).cleanupTerminalSession(uploadId);

        // The associated distributed object must then be deleted
        // through the coordinated deletion mechanism.
        verify(objectService).deleteForRecovery(objectId);
    }

    @Test
    void shouldDeleteObjectForExpiredUpload() throws Exception {

        UUID uploadId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();

        UploadSession session = mock(UploadSession.class);

        when(session.getId()).thenReturn(uploadId);
        when(session.getObjectId()).thenReturn(objectId);
        when(session.getStatus()).thenReturn(UploadStatus.EXPIRED);

        when(sessionRepository.findAllByStatusAndExpiresAtBefore(
                eq(UploadStatus.IN_PROGRESS),
                any()
        )).thenReturn(List.of());

        when(sessionRepository.findAllByStatusIn(
                anyList()
        )).thenReturn(List.of(session));

        when(sessionRepository.findAllByStatusInAndUpdatedAtBefore(
                anyList(),
                any()
        )).thenReturn(List.of());

        worker.cleanup();

        verify(uploadCleanupService).cleanupTerminalSession(uploadId);
        verify(objectService).deleteForRecovery(objectId);
    }

    @Test
    void shouldNotDeleteCompletedObject() throws Exception {

        UUID uploadId = UUID.randomUUID();

        UploadSession session = mock(UploadSession.class);

        when(session.getId()).thenReturn(uploadId);
        when(session.getStatus()).thenReturn(UploadStatus.COMPLETED);

        when(sessionRepository.findAllByStatusAndExpiresAtBefore(
                eq(UploadStatus.IN_PROGRESS),
                any()
        )).thenReturn(List.of());

        when(sessionRepository.findAllByStatusIn(
                anyList()
        )).thenReturn(List.of(session));

        when(sessionRepository.findAllByStatusInAndUpdatedAtBefore(
                anyList(),
                any()
        )).thenReturn(List.of());

        worker.cleanup();

        verify(uploadCleanupService).cleanupTerminalSession(uploadId);

        // Completed objects must remain available to their owners.
        verifyNoInteractions(objectService);
    }

    @Test
    void shouldContinueProcessingWhenOneObjectDeletionFails()
            throws Exception {

        UUID firstUploadId = UUID.randomUUID();
        UUID firstObjectId = UUID.randomUUID();

        UUID secondUploadId = UUID.randomUUID();
        UUID secondObjectId = UUID.randomUUID();

        UploadSession firstSession = mock(UploadSession.class);
        UploadSession secondSession = mock(UploadSession.class);

        when(firstSession.getId()).thenReturn(firstUploadId);
        when(firstSession.getObjectId()).thenReturn(firstObjectId);
        when(firstSession.getStatus()).thenReturn(UploadStatus.ABORTED);

        when(secondSession.getId()).thenReturn(secondUploadId);
        when(secondSession.getObjectId()).thenReturn(secondObjectId);
        when(secondSession.getStatus()).thenReturn(UploadStatus.EXPIRED);

        when(sessionRepository.findAllByStatusAndExpiresAtBefore(
                eq(UploadStatus.IN_PROGRESS),
                any()
        )).thenReturn(List.of());

        when(sessionRepository.findAllByStatusIn(
                anyList()
        )).thenReturn(List.of(firstSession, secondSession));

        when(sessionRepository.findAllByStatusInAndUpdatedAtBefore(
                anyList(),
                any()
        )).thenReturn(List.of());

        // Simulate a failure for the first object's deletion.
        doThrow(new RuntimeException("Storage deletion failed"))
                .when(objectService)
                .deleteForRecovery(firstObjectId);

        // The worker should catch the first failure and continue.
        worker.cleanup();

        verify(uploadCleanupService).cleanupTerminalSession(firstUploadId);
        verify(uploadCleanupService).cleanupTerminalSession(secondUploadId);

        verify(objectService).deleteForRecovery(firstObjectId);
        verify(objectService).deleteForRecovery(secondObjectId);
    }
}