package com.stranger.application.service;


import com.stranger.application.domain.StoredObject;
import com.stranger.application.domain.UploadPart;
import com.stranger.application.domain.UploadPartId;
import com.stranger.application.domain.UploadSession;
import com.stranger.application.exception.InvalidUploadException;
import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.exception.ObjectStateConflictException;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadPartLockRepository;
import com.stranger.application.repository.UploadPartRepository;
import com.stranger.application.storage.PartStorageService;
import com.stranger.application.storage.StoredPart;
import com.stranger.application.websocket.dto.UploadProgressEventType;
import com.stranger.application.websocket.event.UploadProgressApplicationEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;

import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class UploadPartService {

    private final UploadSessionService sessionService;
    private final UploadPartRepository partRepository;
    private final StoredObjectRepository objectRepository;
    private final PartStorageService partStorageService;
    private final UploadPartLockRepository partLockRepository;
    // Allows this service to publish internal Spring application events.
    private final ApplicationEventPublisher applicationEventPublisher;

    @Transactional
    public UploadPart uploadPart(
            UUID uploadId,
            int partNumber,
            MultipartFile file,
            String expectedChecksum,
            UUID ownerId
    ) throws IOException {

        // 1. Validate the uploaded file.
        if (file == null || file.isEmpty()) {
            throw new InvalidUploadException(
                    "Uploaded part cannot be empty."
            );
        }

        // Retrieve the session while checking that the authenticated
        // user owns the associated object.
        UploadSession session =
                sessionService.getActiveSessionForPartUpload(
                        uploadId,
                        ownerId
                );

        // 3. Validate the part number.
        if (partNumber < 1 || partNumber > session.getTotalParts()) {
            throw new InvalidUploadException(
                    "Invalid part number."
            );
        }

        // 4. Retrieve the original object metadata.
        StoredObject object = objectRepository.findById(session.getObjectId())
                .orElseThrow(
                        () -> new ObjectNotFoundException(session.getObjectId())
                );

        // 5. Calculate the expected size of this particular part.
        long offset = (long) (partNumber - 1) * session.getChunkSize();

        long remainingBytes = object.getSizeBytes() - offset;

        long expectedSize = Math.min(
                session.getChunkSize(),
                remainingBytes
        );

        if (file.getSize() != expectedSize) {
            throw new InvalidUploadException(
                    "Invalid part size. Expected " + expectedSize
                            + " bytes but received " + file.getSize() + " bytes."
            );
        }

        // 6. Validate the optional checksum provided by the client.
        String normalizedChecksum = normalizeChecksum(expectedChecksum);

        UploadPartId partId = new UploadPartId(uploadId, partNumber);

        partLockRepository.lockPart(uploadId, partNumber);
        // 7. Check whether this part has already been uploaded.
        Optional<UploadPart> existingPart = partRepository.findById(partId);

        if (existingPart.isPresent()) {

            return handleDuplicatePart(
                    existingPart.get(),
                    uploadId,
                    partNumber,
                    file,
                    normalizedChecksum
            );
        }
        partStorageService.deletePart(uploadId, partNumber);
        // 8. Store the part physically and calculate its checksum.
        StoredPart storedPart;

        try (InputStream input = file.getInputStream()) {

            storedPart = partStorageService.storePart(
                    uploadId,
                    partNumber,
                    input
            );
        }

        // 9. Verify the actual number of stored bytes.
        if (storedPart.sizeBytes() != expectedSize) {

            InvalidUploadException exception =
                    new InvalidUploadException(
                            "Stored part size does not match expected size."
                    );

            cleanupPart(uploadId, partNumber, exception);

            throw exception;
        }

        // 10. Compare against the client-provided checksum, if supplied.
        if (normalizedChecksum != null &&
                !checksumsMatch(normalizedChecksum, storedPart.checksumSha256())) {

            InvalidUploadException exception =
                    new InvalidUploadException(
                            "Uploaded part checksum does not match."
                    );

            cleanupPart(uploadId, partNumber, exception);

            throw exception;
        }

        // 11. Create the database record for this uploaded part.
        UploadPart part = new UploadPart(
                uploadId,
                partNumber,
                storedPart.sizeBytes(),
                storedPart.checksumSha256()
        );

        try {

            // Persist metadata only after the chunk is safely written.
            // Save the uploaded part's metadata in PostgreSQL.
            UploadPart savedPart = partRepository.saveAndFlush(part);

// Calculate the number of parts currently recorded for this upload.
            long completedParts = partRepository.countById_UploadId(uploadId);

// Publish an internal event.
// The WebSocket listener will send it only after this transaction commits.
            applicationEventPublisher.publishEvent(
                    new UploadProgressApplicationEvent(
                            uploadId,
                            UploadProgressEventType.PART_RECEIVED,
                            partNumber,
                            Math.toIntExact(completedParts),
                            session.getTotalParts(),
                            null,
                            null,
                            "Upload part received successfully."
                    )
            );

// Return the persisted part.
            return savedPart;

        } catch (RuntimeException exception) {

            // Remove the stored chunk if metadata persistence fails.
            cleanupPart(uploadId, partNumber, exception);

            throw exception;
        }
    }


    private UploadPart handleDuplicatePart(
            UploadPart existingPart,
            UUID uploadId,
            int partNumber,
            MultipartFile file,
            String expectedChecksum
    ) throws IOException {

        // Calculate metadata for the incoming retry without overwriting
        // the existing chunk on disk.
        StoredPart incomingPart;

        try (InputStream input = file.getInputStream()) {

            incomingPart = partStorageService.calculatePartMetadata(input);
        }

        // A repeated request must contain exactly the same data.
        boolean sameSize =
                existingPart.getSizeBytes() == incomingPart.sizeBytes();

        boolean sameChecksum = checksumsMatch(
                existingPart.getChecksumSha256(),
                incomingPart.checksumSha256()
        );

        if (!sameSize || !sameChecksum) {
            throw new ObjectStateConflictException(
                    "This part number has already been uploaded with different data."
            );
        }

        // Also validate the optional checksum supplied by the client.
        if (expectedChecksum != null &&
                !checksumsMatch(expectedChecksum, incomingPart.checksumSha256())) {

            throw new InvalidUploadException(
                    "Uploaded part checksum does not match."
            );
        }

        // Same part and same contents: treat the retry as successful.
        return existingPart;
    }


    private String normalizeChecksum(String checksum) {

        if (checksum == null || checksum.isBlank()) {
            return null;
        }

        String normalized = checksum.toLowerCase(Locale.ROOT);

        if (!normalized.matches("[0-9a-f]{64}")) {
            throw new InvalidUploadException(
                    "Invalid SHA-256 checksum format."
            );
        }

        return normalized;
    }


    private boolean checksumsMatch(String first, String second) {

        if (first == null || second == null) {
            return false;
        }

        return MessageDigest.isEqual(
                first.getBytes(StandardCharsets.US_ASCII),
                second.getBytes(StandardCharsets.US_ASCII)
        );
    }


    // Keep cleanup separate so the main upload workflow stays readable.
    private void cleanupPart(
            UUID uploadId,
            int partNumber,
            Exception originalException
    ) {

        try {
            partStorageService.deletePart(uploadId, partNumber);

        } catch (IOException cleanupException) {

            originalException.addSuppressed(cleanupException);
        }
    }
}
