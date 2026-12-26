package com.stranger.application.service;

import com.stranger.application.repository.UploadPartRepository;
import com.stranger.application.storage.PartStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UploadAbortServiceTest {

    @Mock
    private UploadSessionService sessionService;

    @Mock
    private UploadPartRepository partRepository;

    @Mock
    private PartStorageService partStorageService;

    @Mock
    private ObjectService objectService;

    private UploadAbortService uploadAbortService;

    private UUID uploadId;
    private UUID ownerId;
    private UUID objectId;

    @BeforeEach
    void setUp() {
        uploadAbortService = new UploadAbortService(
                sessionService,
                partRepository,
                partStorageService,
                objectService
        );

        uploadId = UUID.randomUUID();
        ownerId = UUID.randomUUID();
        objectId = UUID.randomUUID();
    }

    @Test
    void shouldPerformAllCleanupStepsInCorrectOrder() throws IOException {

        // Arrange: prepareAbort returns the object associated with the upload.
        when(sessionService.prepareAbort(uploadId, ownerId))
                .thenReturn(objectId);

        // Act: abort the upload.
        uploadAbortService.abort(uploadId, ownerId);

        // Assert: verify that every cleanup step happened in the correct order.
        InOrder inOrder = inOrder(
                sessionService,
                partStorageService,
                partRepository,
                objectService
        );

        inOrder.verify(sessionService)
                .prepareAbort(uploadId, ownerId);

        inOrder.verify(partStorageService)
                .deleteUpload(uploadId);

        inOrder.verify(partRepository)
                .deleteAllById_UploadId(uploadId);

        inOrder.verify(objectService)
                .deleteForRecovery(objectId);

        inOrder.verifyNoMoreInteractions();
    }

    @Test
    void shouldStopCleanupWhenTemporaryFileDeletionFails() throws IOException {

        // Arrange: successfully prepare the abort operation.
        when(sessionService.prepareAbort(uploadId, ownerId))
                .thenReturn(objectId);

        // Simulate a filesystem cleanup failure.
        doThrow(new IOException("Temporary file deletion failed"))
                .when(partStorageService)
                .deleteUpload(uploadId);

        // Act and assert: the IOException must be propagated.
        assertThrows(
                IOException.class,
                () -> uploadAbortService.abort(uploadId, ownerId)
        );

        // Part metadata and distributed object deletion must not run.
        verify(partRepository, never())
                .deleteAllById_UploadId(any());

        verifyNoInteractions(objectService);
    }

    @Test
    void shouldStopObjectDeletionWhenPartMetadataCleanupFails() throws IOException {

        // Arrange.
        when(sessionService.prepareAbort(uploadId, ownerId))
                .thenReturn(objectId);

        doThrow(new RuntimeException("Part metadata deletion failed"))
                .when(partRepository)
                .deleteAllById_UploadId(uploadId);

        // Act and assert.
        assertThrows(
                RuntimeException.class,
                () -> uploadAbortService.abort(uploadId, ownerId)
        );

        // Distributed object deletion must not run.
        verifyNoInteractions(objectService);
    }

    @Test
    void shouldPropagateDistributedObjectDeletionFailure() throws IOException {

        // Arrange.
        when(sessionService.prepareAbort(uploadId, ownerId))
                .thenReturn(objectId);

        doThrow(new IOException("Storage-node deletion failed"))
                .when(objectService)
                .deleteForRecovery(objectId);

        // Act and assert.
        assertThrows(
                IOException.class,
                () -> uploadAbortService.abort(uploadId, ownerId)
        );

        // Verify that deletion was attempted.
        verify(objectService).deleteForRecovery(objectId);
    }

    @Test
    void shouldStopWhenUploadPreparationFails() throws IOException {

        // Arrange: simulate an ownership or upload-state validation failure.
        when(sessionService.prepareAbort(uploadId, ownerId))
                .thenThrow(new IllegalStateException("Upload cannot be aborted"));

        // Act and assert.
        assertThrows(
                IllegalStateException.class,
                () -> uploadAbortService.abort(uploadId, ownerId)
        );

        // No cleanup operation should happen after preparation fails.
        verifyNoInteractions(
                partStorageService,
                partRepository,
                objectService
        );
    }
}