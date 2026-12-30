package com.stranger.application.service;

// Object lifecycle information.
import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;

// Metadata representing an uploaded part and an upload session.
import com.stranger.application.domain.UploadPart;
import com.stranger.application.domain.UploadSession;

// Application-specific exceptions.
import com.stranger.application.exception.*;

// Records upload completion metrics.
import com.stranger.application.metrics.StoreAppMetrics;

// Database repositories.
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadPartRepository;

// Results returned by the upload-session workflow.
import com.stranger.application.service.records.CompletionStartResult;
import com.stranger.application.service.records.UploadCompletionResult;

// Handles temporary uploaded-part storage.
import com.stranger.application.storage.PartStorageService;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import java.util.HexFormat;
import java.util.List;
import java.util.UUID;


/**
 * Coordinates the completion of distributed multipart uploads.
 *
 * WHY THIS CLASS EXISTS
 *
 * StoreApp supports uploading large objects in smaller parts.
 *
 * Instead of requiring the client to upload an entire large file
 * in one request, the client uploads multiple individual parts.
 *
 * Once all parts have been uploaded, the client requests completion.
 *
 * This service coordinates the process of turning those uploaded
 * parts into a completed distributed object.
 *
 *
 * COMPLETION WORKFLOW
 *
 * 1. Acquire exclusive completion ownership.
 * 2. Return the existing object if completion already succeeded.
 * 3. Retrieve the original object metadata.
 * 4. Retrieve all uploaded parts in their correct order.
 * 5. Validate the number, numbering and size of every part.
 * 6. Calculate the SHA-256 checksum of the complete object.
 * 7. Distribute every part to the required storage nodes.
 * 8. Mark the object ACTIVE and upload session COMPLETED.
 * 9. Remove temporary uploaded parts.
 * 10. Return the completed object.
 *
 *
 * DISTRIBUTION
 *
 * DistributedChunkStorageService handles the actual placement
 * and replication of uploaded parts.
 *
 * This service coordinates distribution but does not directly
 * communicate with individual storage nodes.
 *
 *
 * CHECKSUM VERIFICATION
 *
 * Every uploaded part is checked while the complete object
 * checksum is calculated.
 *
 * DigestInputStream calculates the SHA-256 checksum progressively
 * as the bytes are read.
 *
 * This avoids loading the entire object into application memory.
 *
 *
 * FAILURE HANDLING
 *
 * If completion fails:
 *
 * - A failure metric is recorded.
 * - The completion session is reset for retry.
 * - Successful replicas are preserved.
 * - Temporary uploaded parts are preserved.
 *
 * If resetting the session also fails, that secondary failure
 * is attached to the original exception.
 *
 *
 * TEMPORARY FILE CLEANUP
 *
 * Temporary uploaded parts are deleted only after successful
 * database finalization.
 *
 * If cleanup fails, the completed object remains successful.
 * The cleanup worker can remove the remaining temporary files later.
 */
@Service
@RequiredArgsConstructor
public class UploadCompletionService {

    private static final Logger log =
            LoggerFactory.getLogger(UploadCompletionService.class);


    /*
     * Handles upload-session lifecycle operations.
     *
     * Responsibilities include:
     *
     * - Acquiring completion ownership.
     * - Renewing completion leases.
     * - Resetting failed completion attempts.
     * - Finalizing completed distributed uploads.
     */
    private final UploadSessionService sessionService;


    /*
     * Retrieves the original StoredObject metadata from PostgreSQL.
     */
    private final StoredObjectRepository objectRepository;


    /*
     * Retrieves the metadata of individual uploaded parts.
     */
    private final UploadPartRepository partRepository;


    /*
     * Reads and deletes temporary files belonging to multipart uploads.
     */
    private final PartStorageService partStorageService;


    /*
     * Distributes uploaded parts across the configured storage nodes.
     *
     * This service handles node selection, storage, verification
     * and replica metadata updates.
     */
    private final DistributedChunkStorageService distributedChunkStorageService;


    /*
     * Records successful and failed upload-completion attempts.
     */
    private final StoreAppMetrics storeAppMetrics;


    // ============================================================
    // COMPLETE MULTIPART UPLOAD
    // ============================================================

    /**
     * Completes a distributed multipart upload.
     *
     * The operation acquires completion ownership before starting.
     *
     * If the upload has already completed, the existing object
     * is returned without distributing its parts again.
     *
     * Otherwise, the method validates all uploaded parts,
     * calculates the complete object's checksum and distributes
     * every part to the configured storage nodes.
     *
     * Only after successful distribution does it finalize
     * the database records.
     *
     * @param uploadId unique identifier of the multipart upload
     * @return completed object and whether this call completed it
     * @throws IOException if reading or distributing uploaded data fails
     * @throws ObjectNotFoundException if the associated object does not exist
     * @throws ObjectStateConflictException if the upload cannot be completed
     */
    public UploadCompletionResult complete(
            UUID uploadId,
            UUID ownerId
    ) throws IOException {

        /*
         * STEP 1: Acquire completion ownership.
         *
         * beginOrGetCompletion() determines whether:
         *
         * - The upload is eligible for completion.
         * - Another operation currently owns completion.
         * - The upload has already completed.
         */
        // Verify ownership before acquiring completion or returning
        // an already-completed object.
        CompletionStartResult startResult =
                sessionService.beginOrGetCompletion(
                        uploadId,
                        ownerId
                );


        /*
         * IDEMPOTENT COMPLETION
         *
         * If this upload has already completed successfully,
         * return its existing object.
         *
         * Do not redistribute the uploaded parts.
         */
        if (startResult.alreadyCompleted()) {

            return new UploadCompletionResult(
                    startResult.completedObject().orElseThrow(),
                    false
            );
        }


        // Retrieve the session whose completion was acquired.
        UploadSession session = startResult.session();


        // Retrieve the unique token assigned to this completion attempt.
// Every operation must present this token to prove ownership.
        UUID completionToken = startResult.completionToken()
                .orElseThrow(() -> new IllegalStateException(
                        "New completion attempt has no ownership token."
                ));


        // The session identifies the object being uploaded.
        UUID objectId = session.getObjectId();


        try {

            // ====================================================
            // STEP 2: RETRIEVE ORIGINAL OBJECT METADATA
            // ====================================================

            /*
             * Retrieve the StoredObject associated with this upload.
             *
             * This record contains information such as the original
             * filename, expected file size and current lifecycle status.
             */
            // Retrieve the object only if it belongs to the authenticated user.
            StoredObject object = objectRepository
                    .findByIdAndOwnerId(objectId, ownerId)
                    .orElseThrow(
                            () -> new ObjectNotFoundException(objectId)
                    );


            /*
             * Only UPLOADING objects can enter completion.
             *
             * An ACTIVE object has already completed successfully.
             */
            if (object.getStatus() != ObjectStatus.UPLOADING) {

                throw new ObjectStateConflictException(
                        "Object is not in an uploadable state."
                );
            }


            // ====================================================
            // STEP 3: RETRIEVE UPLOADED PARTS
            // ====================================================

            /*
             * Retrieve every uploaded part in ascending part-number order.
             *
             * Ordering is important because the original object
             * must be reconstructed in the same sequence in which
             * its parts were created.
             */
            List<UploadPart> parts =
                    partRepository.findAllById_UploadIdOrderById_PartNumberAsc(
                            uploadId
                    );


            // ====================================================
            // STEP 4: VALIDATE UPLOADED PARTS
            // ====================================================

            /*
             * Verify that:
             *
             * - Every expected part exists.
             * - Part numbering is sequential.
             * - Every part has its expected size.
             *
             * This prevents incomplete or incorrectly assembled
             * objects from being marked ACTIVE.
             */
            validateParts(
                    session,
                    object,
                    parts
            );

            // ====================================================
// STEP 4.1: VERIFY ACTUAL FILE CONTENT
// ====================================================

            /*
             * Inspect the first uploaded chunk to identify the actual file format.
             *
             * The filename and MIME type are supplied by the client and cannot
             * be trusted as proof of the uploaded file's actual content.
             *
             * Only a small header is read. The complete object is not reconstructed
             * or loaded into memory for this check.
             */
            String detectedContentType;

            try (InputStream signatureInput =
                         partStorageService.loadPart(
                                 uploadId,
                                 parts.get(0).getPartNumber()
                         ).getInputStream()) {

                detectedContentType =
                        FileSignatureDetector.detectContentType(
                                signatureInput,
                                object.getSizeBytes()
                        );
            }


            /*
             * Enforce the image-specific limit using the actual file signature.
             *
             * This catches an oversized JPEG even when the client declares
             * its filename as report.pdf and its MIME type as application/pdf.
             */
            if (sessionService.rejectOversizedImageDuringCompletion(
                    uploadId,
                    completionToken,
                    detectedContentType
            )) {

                throw new OversizedImageUploadException(
                        "Image exceeds the maximum allowed upload size of 10 MiB."
                );
            }


            // ====================================================
            // STEP 5: CALCULATE COMPLETE OBJECT CHECKSUM
            // ====================================================

            /*
             * Read all uploaded parts in sequence and calculate
             * the SHA-256 checksum of the original complete object.
             *
             * UploadPartsInputStream also verifies the individual
             * part contents while reading them.
             */
            String checksum = calculateObjectChecksum(
                    uploadId,
                    completionToken,
                    parts
            );


            // ====================================================
            // STEP 6: DISTRIBUTE UPLOADED PARTS
            // ====================================================

            /*
             * Each uploaded part must be distributed to the required
             * number of storage nodes.
             *
             * DistributedChunkStorageService handles:
             *
             * - Selecting destination nodes.
             * - Uploading part data.
             * - Verifying stored copies.
             * - Recording replica metadata.
             */
            for (UploadPart part : parts) {

                // Retrieve the part's sequential number.
                int partNumber = part.getPartNumber();


                // Distribute the part to its selected storage nodes.
                distributedChunkStorageService.distributeUploadedPart(
                        uploadId,
                        completionToken,
                        partNumber
                );
            }


            // ====================================================
            // STEP 7: FINALIZE DATABASE RECORDS
            // ====================================================

            /*
             * At this point, every uploaded part has been distributed
             * with its required number of confirmed replicas.
             *
             * finishDistributedCompletion() finalizes the database state:
             *
             * - StoredObject becomes ACTIVE.
             * - UploadSession becomes COMPLETED.
             *
             * Both updates happen together in the session service's
             * database transaction.
             */
            StoredObject completedObject =
                    sessionService.finishDistributedCompletion(
                            uploadId,
                            completionToken,
                            checksum,
                            detectedContentType
                    );


            // ====================================================
            // STEP 8: DELETE TEMPORARY UPLOADED PARTS
            // ====================================================

            /*
             * Temporary files are deleted only after successful
             * database finalization.
             *
             * This ensures that uploaded data remains available
             * while completion is still being attempted.
             */
            try {

                partStorageService.deleteUpload(uploadId);

            } catch (IOException cleanupException) {

                /*
                 * The object has already been completed successfully.
                 *
                 * Therefore, temporary-file cleanup failure must not
                 * turn the completed upload into a failed upload.
                 *
                 * The cleanup worker can remove these files later.
                 */
                log.warn(
                        "Unable to remove temporary parts for upload {}",
                        uploadId,
                        cleanupException
                );
            }


            // Record success after the object has been finalized.
            storeAppMetrics.recordUploadCompletionSuccess();


            // Return the completed object and indicate that this call
            // successfully performed the completion operation.
            return new UploadCompletionResult(
                    completedObject,
                    true
            );


        } catch (UploadCompletionLeaseLostException exception) {



            /*
             * The completion worker has lost ownership.
             *
             * Do not attempt to reset the upload because another coordinator
             * may already own a newer completion attempt.
             */
            storeAppMetrics.recordUploadCompletionFailure();

            throw exception;

        } catch ( OversizedImageUploadException exception) {

            /*
             * Invalid uploads must not be automatically reset for retry.
             *
             * Oversized image rejection has already transitioned:
             *
             * StoredObject -> FAILED
             * UploadSession -> ABORTED
             *
             * UploadCleanupWorker will handle temporary-part cleanup.
             */
            storeAppMetrics.recordUploadCompletionFailure();

            throw exception;

        } catch (IOException | RuntimeException exception) {

            // Record the unsuccessful completion attempt.
            storeAppMetrics.recordUploadCompletionFailure();

            /*
             * Do not delete successful replicas or temporary parts.
             *
             * Successful storage-node copies can be reused when the
             * client retries completion.
             *
             * Temporary uploaded parts remain necessary until completion succeeds.
             */
            try {

                // Reset only if this worker still owns the completion lease.
                sessionService.resetCompletionAndPublishFailure(
                        uploadId,
                        completionToken,
                        "Upload completion could not finish. Please retry."
                );

            } catch (RuntimeException resetException) {

                /*
                 * Preserve the original completion failure.
                 *
                 * The reset may fail because this worker lost ownership.
                 * That failure must not replace the original exception.
                 */
                exception.addSuppressed(resetException);
            }

            throw exception;
        }
    }


    // ============================================================
    // CALCULATE COMPLETE OBJECT CHECKSUM
    // ============================================================

    /**
     * Calculates the SHA-256 checksum of the complete uploaded object.
     *
     * Uploaded parts are read sequentially in their original order.
     *
     * The method uses UploadPartsInputStream to:
     *
     * - Read individual temporary part files.
     * - Verify their stored sizes and checksums.
     * - Renew the completion lease after successfully processing parts.
     *
     * DigestInputStream calculates the checksum of the complete
     * reconstructed byte sequence.
     *
     *
     * MEMORY EFFICIENCY
     *
     * The data is streamed directly into OutputStream.nullOutputStream().
     *
     * The bytes are discarded after being read and hashed.
     *
     * This avoids creating another complete copy of the uploaded object
     * in memory or on disk.
     *
     * @param uploadId identifier of the multipart upload
     * @param parts uploaded parts in their original order
     * @return SHA-256 checksum of the complete object
     * @throws IOException if an uploaded part cannot be read or verified
     */
    private String calculateObjectChecksum(
            UUID uploadId,
            UUID completionToken,
            List<UploadPart> parts
    ) throws IOException {

        /*
         * STEP 1: Initialize SHA-256.
         *
         * The digest will represent the complete original object,
         * not an individual uploaded part.
         */
        MessageDigest digest;

        try {

            digest = MessageDigest.getInstance("SHA-256");

        } catch (NoSuchAlgorithmException exception) {

            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable.",
                    exception
            );
        }


        /*
         * STEP 2: Create the sequential uploaded-parts input stream.
         *
         * UploadPartsInputStream reads each part in order and
         * verifies its size and checksum.
         *
         * The callback renews the completion lease after each
         * successfully verified part.
         *
         * STEP 3: Wrap that stream with DigestInputStream.
         *
         * Every byte read from the underlying stream contributes
         * to the complete object's SHA-256 digest.
         */
        try (

                DigestInputStream input = new DigestInputStream(
                        new UploadPartsInputStream(
                                uploadId,
                                parts,
                                partStorageService,

                                // Renew ownership after successfully processing a part.
                                () -> sessionService.renewCompletionLease(
                                        uploadId,
                                        completionToken
                                )
                        ),
                        digest
                )

        ) {

            /*
             * Read the complete uploaded object.
             *
             * The digest is updated automatically as bytes pass through.
             *
             * nullOutputStream() discards the bytes because we only
             * need the checksum, not another copy of the object.
             */
            input.transferTo(
                    OutputStream.nullOutputStream()
            );
        }


        // STEP 4: Finalize the digest and return its hexadecimal form.
        return HexFormat.of().formatHex(
                digest.digest()
        );
    }


    // ============================================================
    // VALIDATE UPLOADED PARTS
    // ============================================================

    /**
     * Validates the uploaded parts before distributed completion.
     *
     * THREE VALIDATIONS ARE PERFORMED.
     *
     * 1. PART COUNT
     *
     * The number of uploaded parts must match the number expected
     * by the upload session.
     *
     * 2. PART NUMBERING
     *
     * Parts must be numbered sequentially:
     *
     * 1, 2, 3, 4, ...
     *
     * 3. PART SIZE
     *
     * Every part must contain its expected number of bytes.
     *
     * Non-final parts normally have the configured chunk size.
     *
     * The final part contains the remaining bytes of the original file.
     *
     *
     * EXAMPLE
     *
     * Original size: 25 MB
     * Chunk size:    10 MB
     *
     * Expected parts:
     *
     * Part 1: 10 MB
     * Part 2: 10 MB
     * Part 3:  5 MB
     *
     * If any part is missing or has an unexpected size,
     * completion is rejected.
     *
     * @param session upload session containing the expected part count
     *                 and chunk size
     * @param object original object containing the total file size
     * @param parts uploaded-part metadata in ascending part-number order
     *
     * @throws ObjectStateConflictException if the uploaded parts
     *         do not match the expected structure
     */
    private void validateParts(
            UploadSession session,
            StoredObject object,
            List<UploadPart> parts
    ) {

        // ========================================================
        // VALIDATE PART COUNT
        // ========================================================

        /*
         * The number of uploaded parts must exactly match
         * the number expected by the upload session.
         */
        if (parts.size() != session.getTotalParts()) {

            throw new ObjectStateConflictException(
                    "Cannot complete upload. Some parts are missing."
            );
        }


        // ========================================================
        // VALIDATE PART NUMBERING AND SIZES
        // ========================================================

        /*
         * Parts are retrieved in ascending order.
         *
         * Therefore, the expected part number at index 0 is 1,
         * at index 1 is 2, and so on.
         */
        for (int index = 0; index < parts.size(); index++) {

            UploadPart part = parts.get(index);


            // Part numbering starts at 1, while Java list indexes start at 0.
            int expectedPartNumber = index + 1;


            // Reject missing, duplicated or incorrectly numbered parts.
            if (part.getPartNumber() != expectedPartNumber) {

                throw new ObjectStateConflictException(
                        "Missing or incorrectly numbered upload part: "
                                + expectedPartNumber
                );
            }


            /*
             * STEP 1: Calculate the byte offset where this part begins.
             *
             * Example with 10 MB chunks:
             *
             * Part 1 offset = 0 MB
             * Part 2 offset = 10 MB
             * Part 3 offset = 20 MB
             *
             * The cast to long occurs before multiplication
             * to avoid integer multiplication overflow.
             */
            long offset = (long) index * session.getChunkSize();


            // Calculate how many original object bytes remain.
            long remaining = object.getSizeBytes() - offset;


            /*
             * Determine the expected size of this part.
             *
             * Math.min() ensures that the last part contains only
             * the remaining bytes when the original file size
             * is not an exact multiple of the configured chunk size.
             */
            long expectedSize = Math.min(
                    session.getChunkSize(),
                    remaining
            );


            // Reject parts whose recorded size differs from the expected size.
            if (part.getSizeBytes() != expectedSize) {

                throw new ObjectStateConflictException(
                        "Invalid size for upload part: " + expectedPartNumber
                );
            }
        }
    }
}