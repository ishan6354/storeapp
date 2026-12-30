package com.stranger.application.ai.service;

import com.stranger.application.ai.domain.AiImagePreview;
import com.stranger.application.ai.domain.AiImagePreviewStatus;
import com.stranger.application.ai.repository.AiImagePreviewRepository;
import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.exception.InvalidRequestException;
import com.stranger.application.exception.ObjectStateConflictException;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.storage.AiImagePreviewStorageService;
import com.stranger.application.storage.LocalObjectStorageService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;

import java.nio.file.NoSuchFileException;

import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import java.time.Instant;

import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Saves a generated preview as a permanent StoreApp object.
 *
 * The service reuses the existing object lifecycle:
 *
 * 1. Validate and lock the preview.
 * 2. Verify the temporary PNG and its checksum.
 * 3. Create or recover the reserved permanent object.
 * 4. Store the PNG in local object storage.
 * 5. Activate the object and queue internal VLM analysis.
 * 6. Mark the preview SAVED.
 *
 * Object metadata, preview lifecycle and VLM job creation
 * participate in the same database transaction.
 *
 * Filesystem writes are recoverable through checksum verification.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiImagePreviewSaveService {

    private static final String GENERATED_FILENAME =
            "stable-diffusion-generated.png";

    private static final String GENERATED_CONTENT_TYPE =
            "image/png";

    private final AiImagePreviewRepository previewRepository;

    private final StoredObjectRepository objectRepository;

    private final AiImagePreviewStorageService previewStorage;

    private final LocalObjectStorageService objectStorage;

    private final AiJobService aiJobService;


    /**
     * Saves a preview and returns its permanent StoreApp object.
     *
     * Repeated calls return the same object when the preview
     * has already been saved successfully.
     */
    @Transactional(rollbackFor = IOException.class)
    public StoredObject save(
            UUID previewId,
            UUID ownerId
    ) throws IOException {

        if (previewId == null || ownerId == null) {
            throw new InvalidRequestException(
                    "Preview ID and owner ID are required."
            );
        }

        /*
         * STEP 1: Lock the preview row.
         *
         * Concurrent Save requests for the same preview must
         * serialize across all coordinator instances.
         */
        AiImagePreview preview = previewRepository
                .findByIdAndOwnerIdForUpdate(
                        previewId,
                        ownerId
                )
                .orElseThrow(() ->
                        new InvalidRequestException(
                                "Image preview was not found."
                        )
                );


        /*
         * STEP 2: Handle an idempotent repeated Save.
         *
         * A completed Save must return the original permanent object.
         * It must not enqueue another VLM job.
         */
        if (preview.getStatus() == AiImagePreviewStatus.SAVED) {

            StoredObject existingObject =
                    findExistingObject(preview);

            if (existingObject.getStatus() != ObjectStatus.ACTIVE) {
                throw new ObjectStateConflictException(
                        "The previously saved object is not ACTIVE."
                );
            }

            verifyExistingObject(
                    existingObject,
                    preview
            );

            return existingObject;
        }


        // Discarded and expired previews cannot be saved.
        if (preview.getStatus() != AiImagePreviewStatus.READY) {
            throw new ObjectStateConflictException(
                    "Only READY previews can be saved."
            );
        }

        Instant now = Instant.now();

        if (preview.isExpiredAt(now)) {
            throw new ObjectStateConflictException(
                    "The image preview has expired."
            );
        }


        /*
         * STEP 3: Verify the temporary preview file.
         *
         * PostgreSQL metadata is authoritative. A missing,
         * truncated or modified file must not become a permanent object.
         */
        String previewChecksum = verifyPreviewFile(preview);

        if (!GENERATED_CONTENT_TYPE.equals(preview.getContentType())) {
            throw new ObjectStateConflictException(
                    "The preview has an unsupported content type."
            );
        }


        /*
         * STEP 4: Find an object created by an earlier Save attempt.
         */
        Optional<StoredObject> existingOptional =
                objectRepository.findBySourcePreviewId(previewId);

        StoredObject object;

        if (existingOptional.isPresent()) {

            object = existingOptional.get();

            if (!Objects.equals(object.getOwnerId(), ownerId)
                    || !Objects.equals(
                            object.getId(),
                            preview.getTargetObjectId()
                    )) {

                throw new ObjectStateConflictException(
                        "Preview object ownership or identifier does not match."
                );
            }

            if (object.getStatus() == ObjectStatus.ACTIVE) {

                verifyExistingObject(
                        object,
                        preview
                );

                preview.markSaved(Instant.now());

                previewRepository.save(preview);

                return object;
            }

            if (object.getStatus() != ObjectStatus.UPLOADING) {

                throw new ObjectStateConflictException(
                        "The reserved object cannot continue its upload lifecycle."
                );
            }

        } else {

            /*
             * The target object UUID was reserved in the preview row.
             *
             * Reject an unrelated database record using that identifier.
             */
            if (objectRepository.existsById(
                    preview.getTargetObjectId()
            )) {

                throw new ObjectStateConflictException(
                        "The reserved object identifier is already in use."
                );
            }

            object = new StoredObject(
                    preview.getTargetObjectId(),
                    GENERATED_FILENAME,
                    GENERATED_CONTENT_TYPE,
                    preview.getSizeBytes(),
                    ownerId,
                    previewId
            );

            object = objectRepository.saveAndFlush(object);
        }


        /*
         * STEP 5: Store or recover the permanent physical file.
         *
         * If a previous attempt wrote the file but its database
         * transaction rolled back, verify and reuse that file.
         *
         * A partial or incorrect file is removed before rewriting.
         */
        String objectChecksum = storeOrRecoverObject(
                object.getId(),
                preview,
                previewChecksum
        );


        /*
         * STEP 6: Reuse StoreApp's normal activation pipeline.
         *
         * This method:
         *
         * - Locks the object row.
         * - Requires UPLOADING status.
         * - Marks the object ACTIVE.
         * - Creates the internal IMAGE_ANALYSIS job.
         *
         * The nested transaction participates in this transaction.
         */
        StoredObject activatedObject =
                aiJobService.activateLocalUploadAndQueueImageAnalysis(
                        ownerId,
                        object.getId(),
                        objectChecksum
                );


        /*
         * STEP 7: Mark the preview as saved.
         *
         * This happens in the same transaction as object activation
         * and internal VLM job creation.
         */
        preview.markSaved(Instant.now());

        previewRepository.save(preview);

        log.info(
                "Generated preview {} saved as object {}.",
                previewId,
                activatedObject.getId()
        );

        return activatedObject;
    }


    /**
     * Retrieves the permanent object associated with a saved preview.
     */
    private StoredObject findExistingObject(
            AiImagePreview preview
    ) {

        StoredObject object = objectRepository
                .findBySourcePreviewId(preview.getId())
                .orElseThrow(() ->
                        new ObjectStateConflictException(
                                "Saved preview has no associated permanent object."
                        )
                );

        if (!Objects.equals(
                object.getId(),
                preview.getTargetObjectId()
        )) {

            throw new ObjectStateConflictException(
                    "Saved preview points to an unexpected object."
            );
        }

        if (!Objects.equals(
                object.getOwnerId(),
                preview.getOwnerId()
        )) {

            throw new ObjectStateConflictException(
                    "Saved preview object ownership is inconsistent."
            );
        }

        return object;
    }


    /**
     * Verifies the preview file against its PostgreSQL metadata.
     *
     * Reads the file as a stream without loading another complete
     * copy into memory.
     */
    private String verifyPreviewFile(
            AiImagePreview preview
    ) throws IOException {

        Resource resource = previewStorage.load(
                preview.getId()
        );

        if (resource.contentLength() != preview.getSizeBytes()) {
            throw new IOException(
                    "Preview file size does not match its metadata."
            );
        }

        MessageDigest digest = createSha256Digest();

        long totalBytes = 0;

        try (
                InputStream input = new DigestInputStream(
                        resource.getInputStream(),
                        digest
                )
        ) {

            byte[] buffer = new byte[8192];

            int bytesRead;

            while ((bytesRead = input.read(buffer)) != -1) {

                if (bytesRead == 0) {
                    continue;
                }

                if (totalBytes > preview.getSizeBytes() - bytesRead) {
                    throw new IOException(
                            "Preview file exceeds its recorded size."
                    );
                }

                totalBytes += bytesRead;
            }
        }

        if (totalBytes != preview.getSizeBytes()) {
            throw new IOException(
                    "Preview file is incomplete."
            );
        }

        String checksum = HexFormat.of().formatHex(
                digest.digest()
        );

        if (!checksum.equals(preview.getChecksumSha256())) {
            throw new IOException(
                    "Preview SHA-256 checksum does not match its metadata."
            );
        }

        return checksum;
    }


    /**
     * Stores the permanent object or recovers a file from a previous
     * interrupted Save attempt.
     */
    private String storeOrRecoverObject(
            UUID objectId,
            AiImagePreview preview,
            String expectedChecksum
    ) throws IOException {

        /*
         * First check whether an earlier attempt already wrote
         * the permanent file.
         */
        try {

            String existingChecksum =
                    objectStorage.calculateChecksum(objectId);

            if (expectedChecksum.equals(existingChecksum)) {

                log.info(
                        "Recovered previously stored file for preview {}.",
                        preview.getId()
                );

                return existingChecksum;
            }

            // The reserved object file is incomplete or incorrect.
            objectStorage.delete(objectId);

            log.warn(
                    "Removed an incomplete permanent file for preview {}.",
                    preview.getId()
            );

        } catch (NoSuchFileException exception) {

            // Normal first Save: the permanent file does not exist yet.
        }


        /*
         * Write the verified preview to the reserved object UUID.
         * LocalObjectStorageService uses CREATE_NEW and calculates SHA-256.
         */
        Resource resource = previewStorage.load(
                preview.getId()
        );

        String storedChecksum;

        try (InputStream input = resource.getInputStream()) {

            storedChecksum = objectStorage.store(
                    objectId,
                    input
            );
        }

        if (!expectedChecksum.equals(storedChecksum)) {

            try {
                objectStorage.delete(objectId);

            } catch (IOException cleanupException) {
                log.error(
                        "Could not remove an object with an unexpected checksum: {}.",
                        objectId,
                        cleanupException
                );
            }

            throw new IOException(
                    "Stored object checksum does not match the generated preview."
            );
        }

        return storedChecksum;
    }


    /**
     * Checks that an already ACTIVE object still matches its preview.
     */
    private void verifyExistingObject(
            StoredObject object,
            AiImagePreview preview
    ) {

        if (!Objects.equals(
                object.getChecksumSha256(),
                preview.getChecksumSha256()
        )) {

            throw new ObjectStateConflictException(
                    "Permanent object checksum does not match its preview."
            );
        }

        if (!GENERATED_CONTENT_TYPE.equals(object.getContentType())
                || object.getSizeBytes() != preview.getSizeBytes()) {

            throw new ObjectStateConflictException(
                    "Permanent object metadata does not match its preview."
            );
        }
    }


    private MessageDigest createSha256Digest() {

        try {

            return MessageDigest.getInstance("SHA-256");

        } catch (NoSuchAlgorithmException exception) {

            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable.",
                    exception
            );
        }
    }
}