package com.stranger.application.ai.rag.service;

import com.stranger.application.ai.service.AiJobService;
import com.stranger.application.ai.rag.domain.DocumentIndexVersion;
import com.stranger.application.ai.rag.domain.QdrantCleanupStatus;
import com.stranger.application.ai.rag.repository.DocumentIndexVersionRepository;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * Coordinates RAG cleanup when a StoreApp source object is deleted.
 *
 * Deletion happens in two phases:
 *
 * 1. Prepare indexing jobs and Qdrant manifests for cleanup.
 * 2. Remove manifests only after every Qdrant cleanup completes.
 *
 * Physical source-object deletion must remain blocked until phase 1
 * returns true.
 */
@Service
@RequiredArgsConstructor
public class RagObjectDeletionService {

    private final AiJobService aiJobService;

    private final DocumentIndexVersionRepository documentIndexVersionRepository;


    /**
     * Requests cancellation of indexing jobs and prepares manifests
     * for Qdrant cleanup.
     *
     * This method deliberately returns false while indexing workers
     * are still running or cancelling.
     *
     * In that situation, manifest preparation is deferred until the
     * worker acknowledges cancellation or cancellation recovery
     * finalizes the expired worker lease.
     *
     * @return true only when all indexing jobs have stopped and all
     *         associated Qdrant cleanup tasks are completed
     */
    @Transactional
    public boolean prepareForObjectDeletion(
            UUID ownerId,
            UUID objectId
    ) {

        validateIdentifiers(ownerId, objectId);

        // Phase 1: Stop all document-indexing workers.
        boolean allJobsStopped =
                aiJobService.cancelDocumentIndexingJobsForObject(
                        ownerId,
                        objectId
                );

        /*
         * Do not mark INDEXING manifests as failed while a worker
         * could still be writing vectors into Qdrant.
         *
         * The cancellation transaction commits when this method
         * returns, preserving the cancellation request.
         */
        if (!allJobsStopped) {
            return false;
        }

        // Phase 2: Lock every manifest associated with this object.
        List<DocumentIndexVersion> manifests =
                documentIndexVersionRepository
                        .findAllByOwnerIdAndObjectIdForUpdate(
                                ownerId,
                                objectId
                        );

        // Prepare each manifest without resetting completed cleanup.
        for (DocumentIndexVersion manifest : manifests) {
            manifest.prepareForObjectDeletion();
        }

        // Persist the state transitions.
        documentIndexVersionRepository.saveAll(manifests);

        // Physical deletion is permitted only after every cleanup finishes.
        return manifests.stream().allMatch(
                manifest ->
                        manifest.getQdrantCleanupStatus()
                                == QdrantCleanupStatus.COMPLETED
        );
    }


    /**
     * Removes manifest rows after successful Qdrant cleanup.
     *
     * This method is intended to execute inside the existing
     * lease-fenced object deletion transaction.
     *
     * The object row is locked by ObjectDeletionCoordinatorService
     * before this method is called.
     *
     * @return true when all manifests were safely removed
     */
    @Transactional
    public boolean deleteManifestsAfterCleanup(
            UUID ownerId,
            UUID objectId
    ) {

        validateIdentifiers(ownerId, objectId);

        List<DocumentIndexVersion> manifests =
                documentIndexVersionRepository
                        .findAllByOwnerIdAndObjectIdForUpdate(
                                ownerId,
                                objectId
                        );

        // Fail closed if even one Qdrant cleanup remains incomplete.
        boolean allCleaned = manifests.stream().allMatch(
                manifest ->
                        manifest.getQdrantCleanupStatus()
                                == QdrantCleanupStatus.COMPLETED
        );

        if (!allCleaned) {
            return false;
        }

        // Remove manifests before deleting the referenced object.
        documentIndexVersionRepository.deleteAll(manifests);

        documentIndexVersionRepository.flush();

        return true;
    }


    /**
     * Validates identifiers used by the deletion lifecycle.
     */
    private void validateIdentifiers(
            UUID ownerId,
            UUID objectId
    ) {

        if (ownerId == null || objectId == null) {
            throw new IllegalArgumentException(
                    "Owner ID and object ID are required."
            );
        }
    }
}