package com.stranger.application.service;

import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;
import com.stranger.application.repository.UploadPartRepository;
import com.stranger.application.repository.UploadSessionRepository;
import com.stranger.application.storage.PartStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UploadCleanupServiceTest {

    @Mock
    private UploadSessionRepository sessionRepository;

    @Mock
    private UploadPartRepository partRepository;

    @Mock
    private PartStorageService partStorageService;

    @Mock
    private UploadSession session;

    private UploadCleanupService cleanupService;

    private UUID uploadId;

    @BeforeEach
    void setUp() {
        cleanupService = new UploadCleanupService(
                sessionRepository,
                partRepository,
                partStorageService
        );

        uploadId = UUID.randomUUID();
    }

    @Test
    void shouldCleanCompletedSession() throws IOException {

        when(sessionRepository.findForCompletion(uploadId))
                .thenReturn(Optional.of(session));

        when(session.getStatus())
                .thenReturn(UploadStatus.COMPLETED);

        boolean result = cleanupService.cleanupTerminalSession(uploadId);

        assertTrue(result);

        verify(partStorageService).deleteUpload(uploadId);
        verify(partRepository).deleteAllById_UploadId(uploadId);
    }

    @Test
    void shouldCleanAbortedSession() throws IOException {

        when(sessionRepository.findForCompletion(uploadId))
                .thenReturn(Optional.of(session));

        when(session.getStatus())
                .thenReturn(UploadStatus.ABORTED);

        assertTrue(cleanupService.cleanupTerminalSession(uploadId));

        verify(partStorageService).deleteUpload(uploadId);
        verify(partRepository).deleteAllById_UploadId(uploadId);
    }

    @Test
    void shouldCleanExpiredSession() throws IOException {

        when(sessionRepository.findForCompletion(uploadId))
                .thenReturn(Optional.of(session));

        when(session.getStatus())
                .thenReturn(UploadStatus.EXPIRED);

        assertTrue(cleanupService.cleanupTerminalSession(uploadId));

        verify(partStorageService).deleteUpload(uploadId);
        verify(partRepository).deleteAllById_UploadId(uploadId);
    }

    @Test
    void shouldNotCleanActiveSession() throws IOException {

        when(sessionRepository.findForCompletion(uploadId))
                .thenReturn(Optional.of(session));

        when(session.getStatus())
                .thenReturn(UploadStatus.IN_PROGRESS);

        assertFalse(cleanupService.cleanupTerminalSession(uploadId));

        verifyNoInteractions(partStorageService, partRepository);
    }

    @Test
    void shouldReturnFalseWhenSessionDoesNotExist() throws IOException {

        when(sessionRepository.findForCompletion(uploadId))
                .thenReturn(Optional.empty());

        assertFalse(cleanupService.cleanupTerminalSession(uploadId));

        verifyNoInteractions(partStorageService, partRepository);
    }

    @Test
    void shouldPurgeOldAbortedSession() throws IOException {

        Instant cutoff = Instant.now();

        when(sessionRepository.findForCompletion(uploadId))
                .thenReturn(Optional.of(session));

        when(session.getStatus())
                .thenReturn(UploadStatus.ABORTED);

        when(session.getUpdatedAt())
                .thenReturn(cutoff.minusSeconds(86400));

        assertTrue(cleanupService.purgeAbortedSession(uploadId, cutoff));

        verify(partStorageService).deleteUpload(uploadId);
        verify(partRepository).deleteAllById_UploadId(uploadId);

        // Object deletion must remain the responsibility of ObjectService.
        verify(sessionRepository, never()).delete(session);
    }

    @Test
    void shouldNotPurgeRecentAbortedSession() throws IOException {

        Instant cutoff = Instant.now();

        when(sessionRepository.findForCompletion(uploadId))
                .thenReturn(Optional.of(session));

        when(session.getStatus())
                .thenReturn(UploadStatus.ABORTED);

        when(session.getUpdatedAt())
                .thenReturn(cutoff.plusSeconds(3600));

        assertFalse(cleanupService.purgeAbortedSession(uploadId, cutoff));

        verifyNoInteractions(partStorageService, partRepository);
    }

    @Test
    void shouldPurgeOldCompletedSessionWithoutDeletingStoredObject()
            throws IOException {

        Instant cutoff = Instant.now();

        when(sessionRepository.findForCompletion(uploadId))
                .thenReturn(Optional.of(session));

        when(session.getStatus())
                .thenReturn(UploadStatus.COMPLETED);

        when(session.getUpdatedAt())
                .thenReturn(cutoff.minusSeconds(86400));

        assertTrue(cleanupService.purgeCompletedSession(uploadId, cutoff));

        verify(partStorageService).deleteUpload(uploadId);
        verify(partRepository).deleteAllById_UploadId(uploadId);

        // Only the upload session history is deleted.
        verify(sessionRepository).delete(session);
    }

    @Test
    void shouldPropagateTemporaryFileDeletionFailure() throws IOException {

        when(sessionRepository.findForCompletion(uploadId))
                .thenReturn(Optional.of(session));

        when(session.getStatus())
                .thenReturn(UploadStatus.ABORTED);

        doThrow(new IOException("Temporary file deletion failed"))
                .when(partStorageService)
                .deleteUpload(uploadId);

        assertThrows(
                IOException.class,
                () -> cleanupService.cleanupTerminalSession(uploadId)
        );

        // Metadata deletion must not happen after filesystem failure.
        verifyNoInteractions(partRepository);
    }
}