package com.stranger.application.service;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.domain.UploadPart;
import com.stranger.application.domain.UploadSession;
import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.exception.ObjectStateConflictException;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadPartRepository;
import com.stranger.application.storage.LocalObjectStorageService;
import com.stranger.application.storage.PartStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;

import java.util.List;
import java.util.UUID;

@Service
public class UploadCompletionService {

    private static final Logger log =
            LoggerFactory.getLogger(UploadCompletionService.class);

    private final UploadSessionService sessionService;
    private final StoredObjectRepository objectRepository;
    private final UploadPartRepository partRepository;

    private final PartStorageService partStorageService;
    private final LocalObjectStorageService objectStorageService;


    public UploadCompletionService(
            UploadSessionService sessionService,
            StoredObjectRepository objectRepository,
            UploadPartRepository partRepository,
            PartStorageService partStorageService,
            LocalObjectStorageService objectStorageService
    ) {

        this.sessionService = sessionService;
        this.objectRepository = objectRepository;
        this.partRepository = partRepository;
        this.partStorageService = partStorageService;
        this.objectStorageService = objectStorageService;
    }


    public UploadCompletionResult complete(UUID uploadId) throws IOException {
        // 1. Attempt to acquire completion ownership.
        // If the upload was already completed, retrieve its existing object.
        CompletionStartResult startResult =
                sessionService.beginOrGetCompletion(uploadId);

        if (startResult.alreadyCompleted()) {

            return new UploadCompletionResult(
                    startResult.completedObject().orElseThrow(),
                    false
            );
        }

        UploadSession session = startResult.session();

        UUID objectId = session.getObjectId();

        boolean objectStored = false;


        try {

            // 2. Retrieve the original object metadata.
            StoredObject object = objectRepository.findById(objectId)
                    .orElseThrow(
                            () -> new ObjectNotFoundException(objectId)
                    );

            if (object.getStatus() != ObjectStatus.UPLOADING) {
                throw new ObjectStateConflictException(
                        "Object is not in an uploadable state."
                );
            }

            // 3. Retrieve every uploaded part in the correct order.
            List<UploadPart> parts =
                    partRepository.findAllById_UploadIdOrderById_PartNumberAsc(
                            uploadId
                    );

            // 4. Verify that all parts are present and correctly sized.
            validateParts(session, object, parts);

            String checksum;

            // 5. Present all temporary parts as one continuous stream.
            try (InputStream input = new UploadPartsInputStream(
                    uploadId,
                    parts,
                    partStorageService,

                    // Renew the completion lease after each verified part.
                    () -> sessionService.renewCompletionLease(uploadId)
            )) {

                // 6. Write the reconstructed object and calculate
                // its final SHA-256 checksum in the same operation.
                checksum = objectStorageService.store(objectId, input);
            }

            objectStored = true;

            // 7. Update object metadata and upload status atomically.
            StoredObject completedObject =
                    sessionService.finishCompletion(uploadId, checksum);

            // 8. Remove temporary chunks after successful finalization.
            try {

                partStorageService.deleteUpload(uploadId);

            } catch (IOException cleanupException) {

                // The object is already completed.
                // Temporary files can be removed by a cleanup worker later.
                log.warn(
                        "Unable to remove temporary parts for upload {}",
                        uploadId,
                        cleanupException
                );
            }

            return new UploadCompletionResult(
                    completedObject,
                    true
            );

        } catch (IOException | RuntimeException exception) {

            // Remove the reconstructed object if finalization failed.
            if (objectStored) {

                try {
                    objectStorageService.delete(objectId);

                } catch (IOException cleanupException) {
                    exception.addSuppressed(cleanupException);
                }
            }

            // Return the session to IN_PROGRESS so completion can be retried.
            try {
                sessionService.resetCompletion(uploadId);

            } catch (RuntimeException resetException) {
                exception.addSuppressed(resetException);
            }

            throw exception;
        }
    }


    private void validateParts(
            UploadSession session,
            StoredObject object,
            List<UploadPart> parts
    ) {

        // Ensure the exact number of expected parts exists.
        if (parts.size() != session.getTotalParts()) {

            throw new ObjectStateConflictException(
                    "Cannot complete upload. Some parts are missing."
            );
        }

        // Validate part numbers and expected sizes.
        for (int index = 0; index < parts.size(); index++) {

            UploadPart part = parts.get(index);

            int expectedPartNumber = index + 1;

            if (part.getPartNumber() != expectedPartNumber) {

                throw new ObjectStateConflictException(
                        "Missing or incorrectly numbered upload part: "
                                + expectedPartNumber
                );
            }

            // Calculate the original byte offset of this part.
            long offset = (long) index * session.getChunkSize();

            long remaining = object.getSizeBytes() - offset;

            long expectedSize = Math.min(
                    session.getChunkSize(),
                    remaining
            );

            if (part.getSizeBytes() != expectedSize) {

                throw new ObjectStateConflictException(
                        "Invalid size for upload part: " + expectedPartNumber
                );
            }
        }
    }
}