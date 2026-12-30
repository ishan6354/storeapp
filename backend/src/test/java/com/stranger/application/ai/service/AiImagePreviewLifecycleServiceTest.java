package com.stranger.application.ai.service;

import com.stranger.application.ai.domain.AiImagePreview;
import com.stranger.application.ai.domain.AiImagePreviewStatus;
import com.stranger.application.ai.repository.AiImagePreviewRepository;
import com.stranger.application.storage.AiImagePreviewStorageService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;


/**
 * Tests the durable lifecycle and filesystem cleanup of generated previews.
 */
@ExtendWith(MockitoExtension.class)
class AiImagePreviewLifecycleServiceTest {

    @Mock
    private AiImagePreviewRepository previewRepository;

    @Mock
    private AiImagePreviewStorageService previewStorage;

    private AiImagePreviewLifecycleService lifecycleService;


    @BeforeEach
    void setUp() {

        lifecycleService = new AiImagePreviewLifecycleService(
                previewRepository,
                previewStorage
        );
    }


    // =========================================================
    // TEST HELPERS
    // =========================================================

    private AiImagePreview createReadyPreview() {

        return new AiImagePreview(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                1024,
                "a".repeat(64),
                512,
                512,
                12345L,
                1500,
                Instant.now().plusSeconds(3600)
        );
    }


    private void stubEmptyFileScans() throws IOException {

        when(previewStorage.deleteStaleStagingFiles(
                any(Instant.class)
        )).thenReturn(0);

        when(previewStorage.findStalePublishedPreviewIds(
                any(Instant.class)
        )).thenReturn(List.of());
    }


    // =========================================================
    // TEST 1: Expire preview and delete its physical file.
    // =========================================================

    @Test
    void shouldExpirePreviewAndDeleteItsFile() throws Exception {

        AiImagePreview preview = createReadyPreview();

        // Simulate a preview whose TTL has elapsed.
        ReflectionTestUtils.setField(
                preview,
                "expiresAt",
                Instant.now().minusSeconds(60)
        );

        when(previewRepository.findExpiredReadyPreviewsForUpdate(
                any(Instant.class),
                eq(100)
        )).thenReturn(List.of(preview));

        // The same transaction should find the newly expired preview.
        when(previewRepository.findTerminalPreviewsPendingFileCleanupForUpdate(
                100
        )).thenReturn(List.of(preview));

        stubEmptyFileScans();

        lifecycleService.cleanupExpiredAndTerminalPreviews();

        assertEquals(
                AiImagePreviewStatus.EXPIRED,
                preview.getStatus()
        );

        assertNotNull(preview.getFileDeletedAt());

        verify(previewRepository).saveAllAndFlush(
                List.of(preview)
        );

        verify(previewStorage).delete(preview.getId());

        verify(previewRepository).saveAll(
                List.of(preview)
        );
    }


    // =========================================================
    // TEST 2: Failed deletion remains pending for another cycle.
    // =========================================================

    @Test
    void shouldKeepFileCleanupPendingWhenDeletionFails()
            throws Exception {

        AiImagePreview preview = createReadyPreview();

        preview.markDiscarded(Instant.now());

        when(previewRepository.findExpiredReadyPreviewsForUpdate(
                any(Instant.class),
                eq(100)
        )).thenReturn(List.of());

        when(previewRepository.findTerminalPreviewsPendingFileCleanupForUpdate(
                100
        )).thenReturn(List.of(preview));

        doThrow(new IOException("Simulated filesystem failure"))
                .when(previewStorage)
                .delete(preview.getId());

        stubEmptyFileScans();

        // A physical deletion failure must not stop the cleanup cycle.
        assertDoesNotThrow(
                () -> lifecycleService.cleanupExpiredAndTerminalPreviews()
        );

        assertEquals(
                AiImagePreviewStatus.DISCARDED,
                preview.getStatus()
        );

        // NULL allows PostgreSQL to select this preview again later.
        assertNull(preview.getFileDeletedAt());

        verify(previewStorage).delete(preview.getId());

        verify(previewRepository).saveAll(
                List.of(preview)
        );
    }


    // =========================================================
    // TEST 3: Never delete a PNG that still has database metadata.
    // =========================================================

    @Test
    void shouldPreserveOldPreviewFileWhenDatabaseRecordExists()
            throws Exception {

        UUID previewId = UUID.randomUUID();

        when(previewRepository.findExpiredReadyPreviewsForUpdate(
                any(Instant.class),
                eq(100)
        )).thenReturn(List.of());

        when(previewRepository.findTerminalPreviewsPendingFileCleanupForUpdate(
                100
        )).thenReturn(List.of());

        when(previewStorage.findStalePublishedPreviewIds(
                any(Instant.class)
        )).thenReturn(List.of(previewId));

        when(previewRepository.existsById(previewId))
                .thenReturn(true);

        when(previewStorage.deleteStaleStagingFiles(
                any(Instant.class)
        )).thenReturn(0);

        lifecycleService.cleanupExpiredAndTerminalPreviews();

        verify(previewRepository).existsById(previewId);

        verify(previewStorage, never()).delete(previewId);
    }


    // =========================================================
    // TEST 4: Delete an old PNG with no database record.
    // =========================================================

    @Test
    void shouldDeleteOldOrphanPreviewFile()
            throws Exception {

        UUID previewId = UUID.randomUUID();

        when(previewRepository.findExpiredReadyPreviewsForUpdate(
                any(Instant.class),
                eq(100)
        )).thenReturn(List.of());

        when(previewRepository.findTerminalPreviewsPendingFileCleanupForUpdate(
                100
        )).thenReturn(List.of());

        when(previewStorage.findStalePublishedPreviewIds(
                any(Instant.class)
        )).thenReturn(List.of(previewId));

        when(previewRepository.existsById(previewId))
                .thenReturn(false);

        when(previewStorage.deleteStaleStagingFiles(
                any(Instant.class)
        )).thenReturn(0);

        lifecycleService.cleanupExpiredAndTerminalPreviews();

        verify(previewRepository).existsById(previewId);

        verify(previewStorage).delete(previewId);
    }
}