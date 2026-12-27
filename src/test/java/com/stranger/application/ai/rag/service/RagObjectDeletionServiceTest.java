package com.stranger.application.ai.rag.service;

import com.stranger.application.ai.rag.domain.DocumentIndexStatus;
import com.stranger.application.ai.rag.domain.DocumentIndexVersion;
import com.stranger.application.ai.rag.domain.DocumentSourceType;
import com.stranger.application.ai.rag.domain.QdrantCleanupStatus;
import com.stranger.application.ai.rag.repository.DocumentIndexVersionRepository;
import com.stranger.application.ai.service.AiJobService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;


@ExtendWith(MockitoExtension.class)
class RagObjectDeletionServiceTest {

    @Mock
    private AiJobService aiJobService;

    @Mock
    private DocumentIndexVersionRepository documentIndexVersionRepository;

    private RagObjectDeletionService deletionService;

    private UUID ownerId;

    private UUID objectId;


    @BeforeEach
    void setUp() {

        deletionService = new RagObjectDeletionService(
                aiJobService,
                documentIndexVersionRepository
        );

        ownerId = UUID.randomUUID();
        objectId = UUID.randomUUID();
    }


    // ============================================================
    // 1. WAIT FOR RUNNING INDEXING JOBS
    // ============================================================

    @Test
    void shouldDeferPreparationWhileIndexingJobsAreStillRunning() {

        when(aiJobService.cancelDocumentIndexingJobsForObject(
                ownerId,
                objectId
        )).thenReturn(false);

        boolean ready = deletionService.prepareForObjectDeletion(
                ownerId,
                objectId
        );

        assertFalse(ready);

        verifyNoInteractions(documentIndexVersionRepository);
    }


    // ============================================================
    // 2. NO MANIFESTS
    // ============================================================

    @Test
    void shouldAllowDeletionWhenObjectHasNoManifests() {

        when(aiJobService.cancelDocumentIndexingJobsForObject(
                ownerId,
                objectId
        )).thenReturn(true);

        when(documentIndexVersionRepository
                .findAllByOwnerIdAndObjectIdForUpdate(ownerId, objectId))
                .thenReturn(List.of());

        boolean ready = deletionService.prepareForObjectDeletion(
                ownerId,
                objectId
        );

        assertTrue(ready);

        verify(documentIndexVersionRepository).saveAll(List.of());
    }


    // ============================================================
    // 3. PUBLISHED MANIFEST
    // ============================================================

    @Test
    void shouldSupersedePublishedManifestAndScheduleCleanup() {

        DocumentIndexVersion manifest = createPublishedManifest();

        when(aiJobService.cancelDocumentIndexingJobsForObject(
                ownerId,
                objectId
        )).thenReturn(true);

        when(documentIndexVersionRepository
                .findAllByOwnerIdAndObjectIdForUpdate(ownerId, objectId))
                .thenReturn(List.of(manifest));

        boolean ready = deletionService.prepareForObjectDeletion(
                ownerId,
                objectId
        );

        assertFalse(ready);

        assertEquals(DocumentIndexStatus.SUPERSEDED, manifest.getStatus());

        assertEquals(
                QdrantCleanupStatus.PENDING,
                manifest.getQdrantCleanupStatus()
        );

        verify(documentIndexVersionRepository).saveAll(List.of(manifest));
    }


    // ============================================================
    // 4. STOPPED INDEXING MANIFEST
    // ============================================================

    @Test
    void shouldFailStoppedIndexingManifestAndScheduleCleanup() {

        DocumentIndexVersion manifest = createIndexingManifest();

        when(aiJobService.cancelDocumentIndexingJobsForObject(
                ownerId,
                objectId
        )).thenReturn(true);

        when(documentIndexVersionRepository
                .findAllByOwnerIdAndObjectIdForUpdate(ownerId, objectId))
                .thenReturn(List.of(manifest));

        boolean ready = deletionService.prepareForObjectDeletion(
                ownerId,
                objectId
        );

        assertFalse(ready);

        assertEquals(DocumentIndexStatus.FAILED, manifest.getStatus());

        assertEquals(
                "SOURCE_OBJECT_DELETING",
                manifest.getFailureCode()
        );

        assertEquals(
                QdrantCleanupStatus.PENDING,
                manifest.getQdrantCleanupStatus()
        );

        verify(documentIndexVersionRepository).saveAll(List.of(manifest));
    }


    // ============================================================
    // 5. ALL CLEANUP ALREADY COMPLETED
    // ============================================================

    @Test
    void shouldAllowDeletionWhenAllManifestCleanupIsCompleted() {

        DocumentIndexVersion first = createCompletedFailedManifest();
        DocumentIndexVersion second = createCompletedSupersededManifest();

        when(aiJobService.cancelDocumentIndexingJobsForObject(
                ownerId,
                objectId
        )).thenReturn(true);

        when(documentIndexVersionRepository
                .findAllByOwnerIdAndObjectIdForUpdate(ownerId, objectId))
                .thenReturn(List.of(first, second));

        boolean ready = deletionService.prepareForObjectDeletion(
                ownerId,
                objectId
        );

        assertTrue(ready);

        assertEquals(
                QdrantCleanupStatus.COMPLETED,
                first.getQdrantCleanupStatus()
        );

        assertEquals(
                QdrantCleanupStatus.COMPLETED,
                second.getQdrantCleanupStatus()
        );

        verify(documentIndexVersionRepository).saveAll(List.of(first, second));
    }


    // ============================================================
    // 6. ONE INCOMPLETE MANIFEST BLOCKS DELETION
    // ============================================================

    @Test
    void shouldBlockDeletionWhenAnyManifestCleanupIsIncomplete() {

        DocumentIndexVersion completed = createCompletedFailedManifest();
        DocumentIndexVersion pending = createIndexingManifest();

        when(aiJobService.cancelDocumentIndexingJobsForObject(
                ownerId,
                objectId
        )).thenReturn(true);

        when(documentIndexVersionRepository
                .findAllByOwnerIdAndObjectIdForUpdate(ownerId, objectId))
                .thenReturn(List.of(completed, pending));

        boolean ready = deletionService.prepareForObjectDeletion(
                ownerId,
                objectId
        );

        assertFalse(ready);

        assertEquals(
                QdrantCleanupStatus.COMPLETED,
                completed.getQdrantCleanupStatus()
        );

        assertEquals(
                QdrantCleanupStatus.PENDING,
                pending.getQdrantCleanupStatus()
        );
    }


    // ============================================================
    // 7. DELETE COMPLETED MANIFESTS
    // ============================================================

    @Test
    void shouldDeleteManifestsOnlyAfterCleanupCompletes() {

        DocumentIndexVersion manifest = createCompletedFailedManifest();

        when(documentIndexVersionRepository
                .findAllByOwnerIdAndObjectIdForUpdate(ownerId, objectId))
                .thenReturn(List.of(manifest));

        boolean deleted = deletionService.deleteManifestsAfterCleanup(
                ownerId,
                objectId
        );

        assertTrue(deleted);

        verify(documentIndexVersionRepository).deleteAll(List.of(manifest));

        verify(documentIndexVersionRepository).flush();
    }


    // ============================================================
    // 8. REFUSE MANIFEST DELETION WITH INCOMPLETE CLEANUP
    // ============================================================

    @Test
    void shouldRetainManifestsWhenCleanupIsIncomplete() {

        DocumentIndexVersion manifest = createIndexingManifest();

        when(documentIndexVersionRepository
                .findAllByOwnerIdAndObjectIdForUpdate(ownerId, objectId))
                .thenReturn(List.of(manifest));

        boolean deleted = deletionService.deleteManifestsAfterCleanup(
                ownerId,
                objectId
        );

        assertFalse(deleted);

        verify(documentIndexVersionRepository, never())
                .deleteAll(anyList());

        verify(documentIndexVersionRepository, never()).flush();
    }


    // ============================================================
    // TEST FIXTURES
    // ============================================================

    private DocumentIndexVersion createIndexingManifest() {

        return new DocumentIndexVersion(
                ownerId,
                objectId,
                UUID.randomUUID(),
                "a".repeat(64),
                DocumentSourceType.DOCUMENT
        );
    }


    private DocumentIndexVersion createPublishedManifest() {

        DocumentIndexVersion manifest = createIndexingManifest();

        manifest.recordIndexedChunks(5);

        manifest.publish(Instant.now(), 1);

        return manifest;
    }


    private DocumentIndexVersion createCompletedFailedManifest() {

        DocumentIndexVersion manifest = createIndexingManifest();

        manifest.markFailed(
                "TEST_FAILURE",
                "Test cleanup."
        );

        completeCleanup(manifest);

        return manifest;
    }


    private DocumentIndexVersion createCompletedSupersededManifest() {

        DocumentIndexVersion manifest = createPublishedManifest();

        manifest.supersede();

        completeCleanup(manifest);

        return manifest;
    }


    private void completeCleanup(DocumentIndexVersion manifest) {

        Instant now = Instant.now();

        UUID cleanupToken = UUID.randomUUID();

        manifest.claimQdrantCleanup(
                cleanupToken,
                now,
                now.plusSeconds(60)
        );

        manifest.completeQdrantCleanup(
                cleanupToken,
                now.plusSeconds(1)
        );
    }
}