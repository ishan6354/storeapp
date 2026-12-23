package com.stranger.application.service;

import com.stranger.application.cache.ObjectMetadataChangedEvent;

import com.stranger.application.domain.*;

import com.stranger.application.exception.InvalidUploadException;
import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.exception.ObjectStateConflictException;
import com.stranger.application.exception.UploadSessionExpiredException;
import com.stranger.application.exception.UploadSessionNotFoundException;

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


@Service
@RequiredArgsConstructor
public class UploadSessionService {

    private final StoredObjectRepository objectRepository;
    private final UploadSessionRepository sessionRepository;
    private final UploadPartRepository partRepository;
    private final PartStorageService partStorageService;
    private final ApplicationEventPublisher applicationEventPublisher;

    @Value("${storeapp.upload.chunk-size:10485760}")
    private final long chunkSize;

    @Value("${storeapp.upload.session-ttl-hours:24}")
    private final long sessionTtlHours;

    @Value("${storeapp.upload.completion-lease-minutes:30}")
    private final long completionLeaseMinutes;

    // Initialize a new multipart upload.
    @Transactional
    public UploadSession initializeUpload(
            String originalFilename,
            String contentType,
            long totalSizeBytes,
            UUID ownerId
    ) {

        // Validate the uploaded file's total size.
        if (totalSizeBytes <= 0) {
            throw new InvalidUploadException(
                    "File size must be greater than zero."
            );
        }

        // Validate storage configuration.
        if (chunkSize <= 0 || sessionTtlHours <= 0) {
            throw new IllegalStateException(
                    "Invalid multipart upload configuration."
            );
        }

        // Sanitize the original filename.
        String filename = sanitizeFilename(originalFilename);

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
                    Optional.of(ownedObject)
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

        // Assign a lease to this completion operation.
        Instant leaseUntil = Instant.now()
                .plus(Duration.ofMinutes(completionLeaseMinutes));

        session.markCompleting(leaseUntil);

        // Persist the state transition before reconstruction begins.
        sessionRepository.saveAndFlush(session);

        return new CompletionStartResult(
                session,
                Optional.empty()
        );
    }


    // Extend the lease held by an active completion operation.
    @Transactional
    public void renewCompletionLease(UUID uploadId) {

        // Acquire an exclusive lock before extending the lease.
        UploadSession session = sessionRepository
                .findForCompletion(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        if (session.getStatus() != UploadStatus.COMPLETING) {
            throw new ObjectStateConflictException(
                    "Upload session is no longer being completed."
            );
        }

        // Extend the lease from the current time.
        Instant newLease = Instant.now()
                .plus(Duration.ofMinutes(completionLeaseMinutes));

        session.renewCompletionLease(newLease);

        sessionRepository.saveAndFlush(session);
    }


    // Finalize a distributed upload and publish the resulting events.
    @Transactional
    public StoredObject finishDistributedCompletion(
            UUID uploadId,
            String checksum
    ) {

        // Acquire an exclusive lock on the upload session.
        UploadSession session = sessionRepository.findForCompletion(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        // Ensure the session is still being completed.
        if (session.getStatus() != UploadStatus.COMPLETING) {
            throw new ObjectStateConflictException(
                    "Upload session is not in COMPLETING state."
            );
        }

        // Retrieve the associated object.
        StoredObject object = objectRepository.findById(session.getObjectId())
                .orElseThrow(
                        () -> new ObjectNotFoundException(session.getObjectId())
                );

        // Ensure the object hasn't already transitioned to another state.
        if (object.getStatus() != ObjectStatus.UPLOADING) {
            throw new ObjectStateConflictException(
                    "Object is not in UPLOADING state."
            );
        }

        // Mark the object ACTIVE and identify its storage mode as DISTRIBUTED.
        object.markDistributedActive(checksum);

        // Mark the upload session as completed.
        session.markCompleted();

        // Persist both changes within the same transaction.
        objectRepository.saveAndFlush(object);
        sessionRepository.saveAndFlush(session);

        // Notify the cache listener that object metadata has changed.
        // The listener evicts the Redis entry after this transaction commits.
        applicationEventPublisher.publishEvent(
                new ObjectMetadataChangedEvent(object.getId())
        );

        // Publish the completion event inside the transaction.
        // The listener delivers it only after the transaction commits.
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


    // Reset a failed completion operation and notify the client that retry is needed.
    @Transactional
    public void resetCompletionAndPublishFailure(
            UUID uploadId,
            String message
    ) {

        // Acquire an exclusive lock on the upload session.
        UploadSession session = sessionRepository.findForCompletion(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        // Only reset a session that is still undergoing completion.
        if (session.getStatus() != UploadStatus.COMPLETING) {
            return;
        }

        // Return the session to IN_PROGRESS so completion can be retried.
        session.markInProgress();

        sessionRepository.saveAndFlush(session);

        // Notify the client that completion needs to be retried.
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


    // Retrieve the part numbers successfully recorded for an upload.


    /**
     * Retrieve the part numbers successfully recorded for an upload.
     *
     * Completed uploads no longer require their individual part records
     * because the cleanup worker removes temporary upload metadata.
     *
     * Since completion is only allowed after all parts are received,
     * we can reconstruct the complete part-number list from totalParts.
     */
    @Transactional(readOnly = true)
    public List<Integer> getUploadedPartNumbers(
            UUID uploadId,
            UUID ownerId
    ) {

        // Retrieve the session and verify that the authenticated user owns it.
        UploadSession session = getOwnedUploadSession(uploadId, ownerId);

        // A completed upload has successfully received every required part.
        // Its individual part records may already have been cleaned up.
        if (session.getStatus() == UploadStatus.COMPLETED) {

            return java.util.stream.IntStream
                    .rangeClosed(1, session.getTotalParts())
                    .boxed()
                    .toList();
        }

        // Active and other non-completed sessions still use their
        // persisted part records as the source of truth.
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

        if (sanitized.isBlank() || sanitized.length() > 255) {
            throw new InvalidUploadException(
                    "Invalid filename."
            );
        }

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