package com.stranger.application.service;

// Object lifecycle states.
import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;

// Upload session and its lifecycle states.
import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;

// Exception raised when the associated object does not exist.
import com.stranger.application.exception.ObjectNotFoundException;

// Database repositories.
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadSessionRepository;

// Handles physical files stored on the coordinator's filesystem.
import com.stranger.application.storage.LocalObjectStorageService;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;


/**
 * Recovers upload sessions whose completion operations were abandoned.
 *
 * WHY THIS SERVICE EXISTS
 *
 * StoreApp supports multipart uploads.
 *
 * A large object is uploaded in smaller pieces, and those pieces
 * are eventually assembled into the final stored object.
 *
 * During completion, the upload session enters the COMPLETING state.
 *
 * If the coordinator crashes or becomes unavailable during this process,
 * the session may remain in COMPLETING even though its original
 * completion operation is no longer running.
 *
 * This service detects expired completion leases and safely returns
 * eligible sessions to the IN_PROGRESS state.
 *
 *
 * RECOVERY PROCESS
 *
 * 1. Retrieve and lock the upload session.
 * 2. Verify that its status is COMPLETING.
 * 3. Check whether its completion lease has expired.
 * 4. Retrieve the associated object.
 * 5. Verify that the object is still UPLOADING.
 * 6. Delete the incomplete final object.
 * 7. Return the upload session to IN_PROGRESS.
 *
 *
 * WHY PRESERVE THE UPLOADED CHUNKS?
 *
 * The original multipart upload data may still be valid.
 *
 * Recovery therefore removes only the incomplete final object.
 *
 * The client can then retry completion without necessarily
 * uploading all the original parts again.
 *
 *
 * CONCURRENCY SAFETY
 *
 * findForCompletion() obtains a database lock on the upload session.
 *
 * This prevents multiple recovery operations from simultaneously
 * modifying the same session.
 *
 *
 * FAILURE HANDLING
 *
 * Database changes are rolled back if physical deletion fails
 * with an IOException.
 *
 * Physical filesystem operations cannot participate in a PostgreSQL
 * transaction, so deletion uses the idempotent deleteIfExists()
 * implementation from LocalObjectStorageService.
 */
@Service
public class UploadRecoveryService {

    /*
     * Retrieves upload sessions and obtains locks while recovering
     * abandoned completion operations.
     */
    private final UploadSessionRepository sessionRepository;


    /*
     * Retrieves the StoredObject associated with an upload session.
     */
    private final StoredObjectRepository objectRepository;


    /*
     * Removes incomplete final objects from local filesystem storage.
     */
    private final LocalObjectStorageService storageService;


    /**
     * Creates the upload recovery service.
     *
     * Spring supplies the required repositories and storage service.
     *
     * @param sessionRepository upload-session database repository
     * @param objectRepository stored-object database repository
     * @param storageService local filesystem storage service
     */
    public UploadRecoveryService(
            UploadSessionRepository sessionRepository,
            StoredObjectRepository objectRepository,
            LocalObjectStorageService storageService
    ) {

        this.sessionRepository = sessionRepository;
        this.objectRepository = objectRepository;
        this.storageService = storageService;
    }


    // ============================================================
    // RECOVER EXPIRED COMPLETION
    // ============================================================

    /**
     * Recovers an upload session whose completion lease has expired.
     *
     * The method only recovers sessions that satisfy all these conditions:
     *
     * 1. The session exists.
     * 2. Its status is COMPLETING.
     * 3. Its completion lease is absent or expired.
     * 4. Its associated object still exists.
     * 5. The associated object remains in the UPLOADING state.
     *
     *
     * SUCCESSFUL RECOVERY
     *
     * When all conditions are satisfied:
     *
     * 1. Delete the incomplete final object.
     * 2. Change the session back to IN_PROGRESS.
     * 3. Persist the updated session.
     * 4. Return true.
     *
     *
     * SKIPPED RECOVERY
     *
     * Return false when:
     *
     * - The session does not exist.
     * - The session is no longer COMPLETING.
     * - Its lease has not expired.
     * - Its associated object is no longer UPLOADING.
     *
     *
     * TRANSACTIONAL BEHAVIOR
     *
     * The database transaction rolls back when an IOException occurs.
     *
     * The filesystem deletion itself cannot be rolled back.
     * However, deleteIfExists() makes repeating the deletion safe.
     *
     * @param uploadId identifier of the upload session
     * @param currentTime reference time used to determine lease expiration
     *
     * @return true if recovery was completed; false if recovery was skipped
     *
     * @throws IOException if the incomplete object cannot be deleted
     * @throws ObjectNotFoundException if the associated object is missing
     */
    @Transactional(rollbackFor = IOException.class)
    public boolean recoverExpiredCompletion(
            UUID uploadId,
            Instant currentTime
    ) throws IOException {

        /*
         * STEP 1: Retrieve the upload session while obtaining
         * an exclusive database lock.
         *
         * The lock prevents concurrent recovery operations from
         * independently processing the same upload session.
         */
        Optional<UploadSession> optionalSession =
                sessionRepository.findForCompletion(uploadId);


        /*
         * The session might already have been removed by another
         * operation.
         *
         * There is nothing left to recover in that case.
         */
        if (optionalSession.isEmpty()) {

            return false;
        }


        // Retrieve the session from the Optional.
        UploadSession session = optionalSession.get();


        /*
         * STEP 2: Verify that completion was actually in progress.
         *
         * We must not recover sessions that have already returned
         * to IN_PROGRESS or moved into another lifecycle state.
         */
        if (session.getStatus() != UploadStatus.COMPLETING) {

            return false;
        }


        /*
         * STEP 3: Check whether the completion lease has expired.
         *
         * The lease expiration identifies when another operation
         * is allowed to recover an abandoned completion.
         */
        Instant leaseUntil = session.getCompletionLeaseUntil();


        /*
         * Recovery is skipped when:
         *
         * - No lease expiration is recorded.
         * - The existing lease expires after currentTime.
         *
         * A lease that expires exactly at currentTime is considered expired.
         */
        if (leaseUntil == null || leaseUntil.isAfter(currentTime)) {

            return false;
        }


        /*
         * STEP 4: Retrieve the object associated with this upload session.
         *
         * The upload session contains the object ID generated
         * when the upload was initialized.
         */
        StoredObject object = objectRepository
                .findById(session.getObjectId())
                .orElseThrow(
                        () -> new ObjectNotFoundException(session.getObjectId())
                );


        /*
         * STEP 5: Verify the object's lifecycle status.
         *
         * We only delete incomplete objects.
         *
         * An ACTIVE object represents a successfully completed upload
         * and must never be removed by this recovery operation.
         */
        if (object.getStatus() != ObjectStatus.UPLOADING) {

            return false;
        }


        /*
         * STEP 6: Remove the incomplete final object.
         *
         * LocalObjectStorageService.delete() uses Files.deleteIfExists().
         *
         * Therefore, this operation succeeds even if an earlier
         * recovery attempt already removed the physical file.
         *
         * The original uploaded chunks are not deleted.
         */
        storageService.delete(object.getId());


        /*
         * STEP 7: Return the upload session to IN_PROGRESS.
         *
         * This allows the completion process to be attempted again.
         *
         * The session's original uploaded-part information remains available.
         */
        session.markInProgress();


        // Persist the recovered upload-session state immediately.
        sessionRepository.saveAndFlush(session);


        /*
         * Recovery succeeded.
         *
         * The session can now be processed through the normal
         * upload-completion workflow again.
         */
        return true;
    }
}