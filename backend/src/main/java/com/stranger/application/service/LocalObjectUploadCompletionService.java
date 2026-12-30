package com.stranger.application.service;

import com.stranger.application.ai.service.AiJobService;
import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StorageMode;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.exception.ObjectStateConflictException;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.storage.LocalObjectStorageService;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.UUID;

/**
 * Writes and activates a direct LOCAL upload while holding
 * an exclusive PostgreSQL lock on its object row.
 *
 * The row lock prevents abandoned-upload recovery from claiming
 * a legitimate upload while its file is still being written.
 */
@Service
@RequiredArgsConstructor
public class LocalObjectUploadCompletionService {

    private final StoredObjectRepository objectRepository;

    private final LocalObjectStorageService storageService;

    private final AiJobService aiJobService;

    /**
     * The database transaction intentionally remains active while
     * the file is written.
     *
     * If the coordinator crashes, PostgreSQL releases the row lock.
     * A recovery worker can then claim the stale UPLOADING record.
     */
    @Transactional(rollbackFor = IOException.class)
    public StoredObject storeAndActivate(
            UUID ownerId,
            UUID objectId,
            InputStream input
    ) throws IOException {

        StoredObject object = objectRepository
                .findForUploadCompletion(objectId)
                .orElseThrow(() -> new ObjectNotFoundException(objectId));

        if (!Objects.equals(object.getOwnerId(), ownerId)) {
            throw new ObjectNotFoundException(objectId);
        }

        if (object.getStatus() != ObjectStatus.UPLOADING
                || object.getStorageMode() != StorageMode.LOCAL) {

            throw new ObjectStateConflictException(
                    "The LOCAL upload is no longer eligible for completion."
            );
        }

        String checksum = storageService.store(objectId, input);

        /*
         * This existing service locks and revalidates the object
         * before activation and image-analysis job creation.
         *
         * Its transaction joins the transaction holding our row lock.
         */
        return aiJobService.activateLocalUploadAndQueueImageAnalysis(
                ownerId,
                objectId,
                checksum
        );
    }
}