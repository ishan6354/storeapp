package com.stranger.application.service;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.domain.UploadPart;
import com.stranger.application.domain.UploadSession;

import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.exception.ObjectStateConflictException;

import com.stranger.application.metrics.StoreAppMetrics;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadPartRepository;

import com.stranger.application.service.records.CompletionStartResult;
import com.stranger.application.service.records.UploadCompletionResult;
import com.stranger.application.storage.PartStorageService;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;

import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class UploadCompletionService {

    private static final Logger log =
            LoggerFactory.getLogger(UploadCompletionService.class);

    private final UploadSessionService sessionService;
    private final StoredObjectRepository objectRepository;
    private final UploadPartRepository partRepository;

    private final PartStorageService partStorageService;

    // Handles distribution of uploaded parts across storage nodes.
    private final DistributedChunkStorageService distributedChunkStorageService;
    // Records upload completion metrics for Prometheus.
    private final StoreAppMetrics storeAppMetrics;


    public UploadCompletionResult complete(UUID uploadId) throws IOException {

        // 1. Attempt to acquire completion ownership.
        // If the upload was already completed, return its existing object.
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

            // 4. Verify that all expected parts are present
            // and have the correct sizes.
            validateParts(session, object, parts);

            // 5. Calculate the checksum of the complete original object.
            // This also reads and verifies every individual temporary part.
            String checksum = calculateObjectChecksum(uploadId, parts);

            // 6. Distribute every uploaded part to its selected storage nodes.
            for (UploadPart part : parts) {

                // Retrieve the original part number.
                int partNumber = part.getPartNumber();

                // Store this part on the required number of storage nodes.
                distributedChunkStorageService.distributeUploadedPart(
                        uploadId,
                        partNumber
                );
            }

            // At this point, every part must have its required
            // number of confirmed replicas.

            // 7. Mark the object ACTIVE and the upload session COMPLETED.
            // Both database updates happen in one transaction.
            StoredObject completedObject =
                    sessionService.finishDistributedCompletion(
                            uploadId,
                            checksum
                    );

            // 8. Remove temporary chunks only after successful finalization.
            try {

                partStorageService.deleteUpload(uploadId);

            } catch (IOException cleanupException) {

                // The object is already completed.
                // The cleanup worker can remove these files later.
                log.warn(
                        "Unable to remove temporary parts for upload {}",
                        uploadId,
                        cleanupException
                );
            }

            // Record success only after the upload has been finalized.
            storeAppMetrics.recordUploadCompletionSuccess();

            return new UploadCompletionResult(
                    completedObject,
                    true
            );

        }
        catch (IOException | RuntimeException exception) {
            // Record the failed completion attempt.
            storeAppMetrics.recordUploadCompletionFailure();

            // Do not delete successful replicas or temporary upload chunks.
            // They can be reused when the client retries completion.

            try {

                // Reset the session and publish a retryable failure notification.
                sessionService.resetCompletionAndPublishFailure(
                        uploadId,
                        "Upload completion could not finish. Please retry."
                );

            } catch (RuntimeException resetException) {

                // Preserve the original completion failure.
                exception.addSuppressed(resetException);
            }

            throw exception;
        }
    }


    private String calculateObjectChecksum(
            UUID uploadId,
            List<UploadPart> parts
    ) throws IOException {

        // Create SHA-256 for the complete object.
        MessageDigest digest;

        try {

            digest = MessageDigest.getInstance("SHA-256");

        } catch (NoSuchAlgorithmException exception) {

            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable.",
                    exception
            );
        }

        // Reuse our existing sequential stream.
        // It verifies each part's size and checksum while reading.
        try (
                DigestInputStream input = new DigestInputStream(
                        new UploadPartsInputStream(
                                uploadId,
                                parts,
                                partStorageService,

                                // Renew the completion lease after each
                                // successfully verified part.
                                () -> sessionService.renewCompletionLease(uploadId)
                        ),
                        digest
                )
        ) {

            // Read all parts in order and discard the actual bytes.
            // DigestInputStream calculates the complete object's checksum.
            input.transferTo(OutputStream.nullOutputStream());
        }

        // Return the checksum of the complete original file.
        return HexFormat.of().formatHex(digest.digest());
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
