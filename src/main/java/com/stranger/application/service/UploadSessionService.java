package com.stranger.application.service;

import com.stranger.application.ai.service.AiJobService;
import com.stranger.application.cache.ObjectMetadataChangedEvent;

import com.stranger.application.domain.*;

import com.stranger.application.exception.*;

import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadPartRepository;
import com.stranger.application.repository.UploadSessionRepository;

import com.stranger.application.service.records.CompletionStartResult;

import com.stranger.application.storage.PartStorageService;

import com.stranger.application.websocket.dto.UploadProgressEventType;
import com.stranger.application.websocket.event.UploadProgressApplicationEvent;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;

import java.time.Duration;
import java.time.Instant;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;


@Service
@RequiredArgsConstructor
public class UploadSessionService {

    private final StoredObjectRepository objectRepository;
    private final UploadSessionRepository sessionRepository;
    private final UploadPartRepository partRepository;
    private final PartStorageService partStorageService;
    private final ApplicationEventPublisher applicationEventPublisher;

    private final UploadSizeValidator uploadSizeValidator;

    @Value("${storeapp.upload.chunk-size:10485760}")
    private final long chunkSize;

    @Value("${storeapp.upload.session-ttl-hours:24}")
    private final long sessionTtlHours;

    @Value("${storeapp.upload.completion-lease-minutes:30}")
    private final long completionLeaseMinutes;

    // Creates internal VLM analysis jobs after successful image uploads.
    private final AiJobService aiJobService;

    // Initialize a new multipart upload.
    @Transactional
    public UploadSession initializeUpload(
            String originalFilename,
            String contentType,
            long totalSizeBytes,
            UUID ownerId
    ) {

        // Sanitize the filename before applying upload-specific limits.
        String filename = sanitizeFilename(originalFilename);

        
        UploadMetadataValidator.validateContentType(contentType);
// Validate the general limit; actual image validation occurs during completion.
        uploadSizeValidator.validate(totalSizeBytes);

        if (chunkSize <= 0
                || sessionTtlHours <= 0
                || completionLeaseMinutes <= 0) {

            throw new IllegalStateException(
                    "Invalid multipart upload configuration."
            );
        }



        // Calculate the number of required chunks.
        long totalPartsLong = 1 + ((totalSizeBytes - 1) / chunkSize);

        if (totalPartsLong > Integer.MAX_VALUE) {
            throw new InvalidUploadException(
                    "File requires too many upload parts."
            );
        }

        int totalParts = (int) totalPartsLong;

        // Create the object metadata.
        StoredObject object = new StoredObject(
                filename,
                contentType,
                totalSizeBytes,
                ownerId,
                StorageMode.DISTRIBUTED
        );

        // Persist the object before creating its upload session.
        StoredObject savedObject = objectRepository.saveAndFlush(object);

        // Calculate the upload session expiration time.
        Instant expiresAt = Instant.now()
                .plus(Duration.ofHours(sessionTtlHours));

        // Create and persist the upload session.
        UploadSession session = new UploadSession(
                savedObject.getId(),
                chunkSize,
                totalParts,
                expiresAt
        );

        UploadSession savedSession = sessionRepository.saveAndFlush(session);

        // Publish the initialization event.
        // The WebSocket listener delivers it only after the transaction commits.
        applicationEventPublisher.publishEvent(
                new UploadProgressApplicationEvent(
                        savedSession.getId(),
                        UploadProgressEventType.UPLOAD_INITIALIZED,
                        null,
                        0,
                        savedSession.getTotalParts(),
                        null,
                        null,
                        "Upload session initialized successfully."
                )
        );

        return savedSession;
    }


    // Retrieve a session while acquiring a shared lock for part uploading.
    @Transactional
    public UploadSession getActiveSessionForPartUpload(
            UUID uploadId,
            UUID ownerId
    ){

        // The lock remains held until the calling UploadPartService
        // transaction completes.
        UploadSession session = sessionRepository.findForPartUpload(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        // Verify ownership while the upload session lock is held.
        requireOwnedObject(session, ownerId);

        if (session.getStatus() != UploadStatus.IN_PROGRESS) {
            throw new ObjectStateConflictException(
                    "Upload session is not accepting new parts."
            );
        }

        if (!session.getExpiresAt().isAfter(Instant.now())) {
            throw new UploadSessionExpiredException(uploadId);
        }

        return session;
    }


    // Acquire completion ownership or return an already completed object.
    @Transactional
    public CompletionStartResult beginOrGetCompletion(
            UUID uploadId,
            UUID ownerId
    ) {

        // Acquire an exclusive lock on the upload session.
        // This serializes concurrent completion and abort requests.
        UploadSession session = sessionRepository
                .findForCompletion(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        // Verify ownership before allowing completion or returning
// an already completed object.
        StoredObject ownedObject = requireOwnedObject(session, ownerId);

        // If completion already succeeded, return the existing object.
        // If completion already succeeded, return the existing object.
        if (session.getStatus() == UploadStatus.COMPLETED) {

            // A completed session must have an ACTIVE object.
            if (ownedObject.getStatus() != ObjectStatus.ACTIVE) {
                throw new IllegalStateException(
                        "Completed upload has no ACTIVE object."
                );
            }

            return new CompletionStartResult(
                    session,
                    Optional.of(ownedObject),
                    Optional.empty()
            );
        }

        // Don't start another reconstruction while one is already running.
        if (session.getStatus() == UploadStatus.COMPLETING) {

            throw new ObjectStateConflictException(
                    "Upload completion is already in progress."
            );
        }

        // Only IN_PROGRESS sessions can begin completion.
        if (session.getStatus() != UploadStatus.IN_PROGRESS) {

            throw new ObjectStateConflictException(
                    "Upload session cannot be completed in its current state."
            );
        }

        // Reject expired sessions.
        if (!session.getExpiresAt().isAfter(Instant.now())) {

            throw new UploadSessionExpiredException(uploadId);
        }

        // Generate a fresh ownership token for this completion attempt.
        UUID completionToken = UUID.randomUUID();

// Calculate the expiration timestamp of this completion lease.
        Instant leaseUntil = Instant.now()
                .plus(Duration.ofMinutes(completionLeaseMinutes));

// Persist the completion status, token, and expiration together.
        session.markCompleting(completionToken, leaseUntil);

        sessionRepository.saveAndFlush(session);

// Return the token to the worker so it can prove ownership
// during all subsequent completion operations.
        return new CompletionStartResult(
                session,
                Optional.empty(),
                Optional.of(completionToken)
        );
    }


    // Extend the lease held by an active completion operation.
    @Transactional
    public void renewCompletionLease(
            UUID uploadId,
            UUID completionToken
    ) {

        UploadSession session = sessionRepository
                .findForCompletion(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        requireActiveCompletionLease(session, completionToken);

        Instant newLease = Instant.now()
                .plus(Duration.ofMinutes(completionLeaseMinutes));

        session.renewCompletionLease(completionToken, newLease);

        sessionRepository.saveAndFlush(session);
    }


    /**
     * Permanently rejects an oversized image during distributed upload
     * completion.
     *
     * The caller must first verify the actual image signature.
     *
     * Returns true when the image exceeds the configured limit and
     * the upload is transitioned to FAILED / ABORTED.
     *
     * Returns false when the image is within the configured limit.
     *
     * The session and object are locked in the same order used by
     * normal distributed completion: session first, object second.
     */
    @Transactional
    public boolean rejectOversizedImageDuringCompletion(
            UUID uploadId,
            UUID completionToken
    ) {

        return rejectOversizedImageDuringCompletion(
                uploadId,
                completionToken,
                "image/verified"
        );
    }

    @Transactional
    public boolean rejectOversizedImageDuringCompletion(
            UUID uploadId,
            UUID completionToken,
            String detectedContentType
    ) {

        // Acquire the upload-session lock.
        UploadSession session = sessionRepository
                .findForCompletion(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        // Verify that this coordinator still owns completion.
        requireActiveCompletionLease(session, completionToken);

        // Lock the associated object.
        StoredObject object = objectRepository
                .findForUploadCompletion(session.getObjectId())
                .orElseThrow(
                        () -> new ObjectNotFoundException(session.getObjectId())
                );

        if (object.getStatus() != ObjectStatus.UPLOADING) {
            throw new ObjectStateConflictException(
                    "Object is not in UPLOADING state."
            );
        }

        try {

            // The caller has verified that the actual bytes represent
            // an image, regardless of the declared filename or MIME type.
            uploadSizeValidator.validateDetectedContent(
                    object.getSizeBytes(),
                    object.getOriginalFilename(),
                    object.getContentType(),
                    detectedContentType
            );

            return false;

        } catch (InvalidUploadException exception) {

            // Permanently reject the oversized image.
            object.markFailed();

            // Mark the session terminal and clear its completion lease.
            session.markAborted();

            objectRepository.saveAndFlush(object);
            sessionRepository.saveAndFlush(session);

            return true;
        }
    }


    // Finalize a distributed upload only when the caller still owns its lease.
    @Transactional
    public StoredObject finishDistributedCompletion(
            UUID uploadId,
            UUID completionToken,
            String checksum
    ) {

        return finishDistributedCompletionInternal(
                uploadId,
                completionToken,
                checksum,
                null,
                false
        );
    }

    /**
     * Finalizes a distributed upload using the detected file signature.
     */
    @Transactional
    public StoredObject finishDistributedCompletion(
            UUID uploadId,
            UUID completionToken,
            String checksum,
            String detectedContentType
    ) {

        return finishDistributedCompletionInternal(
                uploadId,
                completionToken,
                checksum,
                detectedContentType,
                true
        );
    }

    /**
     * Shared finalization logic.
     *
     * Both public entry points retain the same locking, lease checks,
     * transaction and event-publication behaviour.
     */
    private StoredObject finishDistributedCompletionInternal(
            UUID uploadId,
            UUID completionToken,
            String checksum,
            String detectedContentType,
            boolean signatureInspected
    ) {

        UploadSession session = sessionRepository
                .findForCompletion(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        requireActiveCompletionLease(session, completionToken);

        StoredObject object = objectRepository
                .findForUploadCompletion(session.getObjectId())
                .orElseThrow(
                        () -> new ObjectNotFoundException(session.getObjectId())
                );

        if (object.getStatus() != ObjectStatus.UPLOADING) {
            throw new ObjectStateConflictException(
                    "Object is not in UPLOADING state."
            );
        }

        String resolvedContentType = signatureInspected
                ? FileSignatureDetector.resolveContentType(
                        detectedContentType,
                        object.getContentType()
                )
                : object.getContentType();

        object.markDistributedActive(
                checksum,
                resolvedContentType
        );
        session.markCompleted(completionToken);

        objectRepository.saveAndFlush(object);
        sessionRepository.saveAndFlush(session);


        /*
         * Queue internal VLM analysis for successfully completed images.
         *
         * The AI job is created inside this transaction, so object
         * activation, upload completion, and job creation commit together.
         *
         * Non-image uploads are ignored by AiJobService.
         */
        aiJobService.queueImageAnalysisForActiveObject(
                object.getOwnerId(),
                object.getId()
        );

        applicationEventPublisher.publishEvent(
                new ObjectMetadataChangedEvent(object.getId())
        );

        applicationEventPublisher.publishEvent(
                new UploadProgressApplicationEvent(
                        uploadId,
                        UploadProgressEventType.UPLOAD_COMPLETED,
                        null,
                        session.getTotalParts(),
                        session.getTotalParts(),
                        null,
                        null,
                        "Object successfully uploaded and replicated."
                )
        );

        return object;
    }


    // Reset a failed completion only when the caller still owns its lease.
    @Transactional
    public void resetCompletionAndPublishFailure(
            UUID uploadId,
            UUID completionToken,
            String message
    ) {

        UploadSession session = sessionRepository
                .findForCompletion(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        requireActiveCompletionLease(session, completionToken);

        session.markInProgress(completionToken);

        sessionRepository.saveAndFlush(session);

        applicationEventPublisher.publishEvent(
                new UploadProgressApplicationEvent(
                        uploadId,
                        UploadProgressEventType.UPLOAD_RETRY_REQUIRED,
                        null,
                        null,
                        session.getTotalParts(),
                        null,
                        null,
                        message
                )
        );
    }



    /**
     * Ensures that the caller still owns the active completion lease.
     *
     * The session must be COMPLETING, the supplied token must match
     * the persisted token, and the lease must not have expired.
     *
     * The caller must acquire the upload-session database lock first.
     */
    private void requireActiveCompletionLease(
            UploadSession session,
            UUID expectedToken
    ) {

        Instant now = Instant.now();

        boolean validStatus =
                session.getStatus() == UploadStatus.COMPLETING;

        boolean validToken =
                expectedToken != null
                        && expectedToken.equals(session.getCompletionLeaseToken());

        boolean validExpiration =
                session.getCompletionLeaseUntil() != null
                        && session.getCompletionLeaseUntil().isAfter(now);

        if (!validStatus || !validToken || !validExpiration) {
            throw new UploadCompletionLeaseLostException(
                    "The completion operation no longer owns an active lease."
            );
        }
    }


    // Retrieve an upload session using its UUID.
    public UploadSession getUploadSession(UUID uploadId) {

        return sessionRepository.findById(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );
    }


    // Retrieve an upload session only when its associated object
// belongs to the specified user.
    @Transactional(readOnly = true)
    public UploadSession getOwnedUploadSession(
            UUID uploadId,
            UUID ownerId
    ) {

        UploadSession session = sessionRepository.findById(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        requireOwnedObject(session, ownerId);

        return session;
    }



    /**
     * Retrieves the part numbers successfully uploaded for a session.
     *
     * Completed uploads retain their session history after temporary
     * part records have been removed by the cleanup worker.
     *
     * Since completion validates every expected part, their numbers
     * can safely be reconstructed from the session's totalParts value.
     */
    @Transactional(readOnly = true)
    public List<Integer> getUploadedPartNumbers(
            UUID uploadId,
            UUID ownerId
    ) {

        // Retrieve the session and verify that the user owns its object.
        UploadSession session = getOwnedUploadSession(uploadId, ownerId);

        // Completed uploads have received every expected part.
        if (session.getStatus() == UploadStatus.COMPLETED) {

            return IntStream
                    .rangeClosed(1, session.getTotalParts())
                    .boxed()
                    .toList();
        }

        // For unfinished uploads, PostgreSQL remains the source of truth.
        return partRepository
                .findAllById_UploadIdOrderById_PartNumberAsc(uploadId)
                .stream()
                .map(UploadPart::getPartNumber)
                .toList();
    }


    // Prepare an upload session and its object for abort.
    @Transactional
    public UUID prepareAbort(UUID uploadId, UUID ownerId){

        // Acquire an exclusive lock so no part upload or completion
        // operation can modify this session simultaneously.
        UploadSession session = sessionRepository
                .findForCompletion(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        // Verify ownership before changing the session or object.
        StoredObject object = requireOwnedObject(session, ownerId);

        UploadStatus currentStatus = session.getStatus();

        // A completed upload cannot be aborted.
        // The user must delete the completed object instead.
        if (currentStatus == UploadStatus.COMPLETED) {
            throw new ObjectStateConflictException(
                    "Completed uploads cannot be aborted. Delete the object instead."
            );
        }

        // Completion must finish or recover before an abort can proceed.
        if (currentStatus == UploadStatus.COMPLETING) {
            throw new ObjectStateConflictException(
                    "Cannot abort an upload while completion is in progress."
            );
        }

        // An already aborted or expired session can still require cleanup.
        // Therefore, we don't return early for these states.

        // Only incomplete objects should be marked as FAILED.
        if (object.getStatus() == ObjectStatus.UPLOADING) {

            object.markFailed();

            objectRepository.saveAndFlush(object);

        } else if (object.getStatus() != ObjectStatus.FAILED) {

            throw new ObjectStateConflictException(
                    "Object cannot be aborted in its current state."
            );
        }

        // Mark the session as ABORTED unless it has already expired.
        if (currentStatus != UploadStatus.ABORTED
                && currentStatus != UploadStatus.EXPIRED) {

            session.markAborted();

            sessionRepository.saveAndFlush(session);
        }
        // Return the associated object ID so the caller can clean up
        // any distributed chunks belonging to this failed upload.
        return session.getObjectId();
    }


    // Expire an upload session if its expiration time has passed.
    @Transactional
    public boolean expireIfDue(UUID uploadId, Instant currentTime) {

        // Acquire an exclusive lock and retrieve the latest session state.
        UploadSession session = sessionRepository
                .findForCompletion(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        // Another operation may have changed the session since it was queried.
        if (session.getStatus() != UploadStatus.IN_PROGRESS) {
            return false;
        }

        // Recheck expiration after acquiring the lock.
        if (session.getExpiresAt().isAfter(currentTime)) {
            return false;
        }

        // Retrieve the associated object.
        StoredObject object = objectRepository
                .findById(session.getObjectId())
                .orElseThrow(
                        () -> new ObjectNotFoundException(session.getObjectId())
                );

        // Mark the incomplete object as failed.
        if (object.getStatus() == ObjectStatus.UPLOADING) {

            object.markFailed();

            objectRepository.saveAndFlush(object);
        }

        // Mark the upload session as expired.
        session.markExpired();

        sessionRepository.saveAndFlush(session);

        return true;
    }


    // Remove directory information from the client-provided filename.
    private String sanitizeFilename(String filename) {

        if (filename == null || filename.isBlank()) {
            throw new InvalidUploadException(
                    "Filename cannot be empty."
            );
        }

        String normalized = filename.replace('\\', '/');

        String sanitized = normalized.substring(
                normalized.lastIndexOf('/') + 1
        );

        if (sanitized.isBlank()) {
            throw new InvalidUploadException(
                    "Invalid filename."
            );
        }

        
        UploadMetadataValidator.validateFilename(sanitized);

        return sanitized;
    }


    // Reconcile physical part files with the part records in PostgreSQL.
    @Transactional
    public void reconcileParts(UUID uploadId) throws IOException {

        // Acquire an exclusive lock so no chunk upload or completion
        // operation can modify this session during reconciliation.
        UploadSession session = sessionRepository
                .findForCompletion(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        // Only incomplete uploads require part reconciliation.
        if (session.getStatus() != UploadStatus.IN_PROGRESS) {
            return;
        }

        // Let the expiration worker handle sessions that have expired.
        if (!session.getExpiresAt().isAfter(Instant.now())) {
            return;
        }

        // Retrieve all part metadata currently recorded in PostgreSQL.
        List<UploadPart> recordedParts =
                partRepository.findAllById_UploadIdOrderById_PartNumberAsc(
                        uploadId
                );

        // Retrieve the part numbers physically present on disk.
        Set<Integer> storedPartNumbers =
                partStorageService.listStoredPartNumbers(uploadId);

        // Build a set of part numbers known to PostgreSQL.
        Set<Integer> recordedPartNumbers = new HashSet<>();

        for (UploadPart part : recordedParts) {
            recordedPartNumbers.add(part.getPartNumber());
        }

        // Identify and remove physical chunks without database records.
        for (Integer partNumber : storedPartNumbers) {

            if (partNumber < 1
                    || partNumber > session.getTotalParts()
                    || !recordedPartNumbers.contains(partNumber)) {

                partStorageService.deletePart(uploadId, partNumber);
            }
        }

        // Identify and remove database records whose physical files
        // no longer exist.
        for (UploadPart part : recordedParts) {

            if (!storedPartNumbers.contains(part.getPartNumber())) {

                UploadPartId partId = part.getId();

                partRepository.deleteById(partId);
            }
        }
    }
    // Retrieves the object associated with a session only if the
// authenticated user owns it.
//
// Returning UploadSessionNotFoundException for an ownership mismatch
// prevents users from discovering other users' upload sessions.
    private StoredObject requireOwnedObject(
            UploadSession session,
            UUID ownerId
    ) {

        return objectRepository
                .findByIdAndOwnerId(session.getObjectId(), ownerId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(session.getId())
                );
    }
}