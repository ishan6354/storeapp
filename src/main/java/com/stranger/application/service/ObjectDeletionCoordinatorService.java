package com.stranger.application.service;

import com.stranger.application.ai.rag.service.RagObjectDeletionService;

// Object lifecycle states, such as ACTIVE, UPLOADING and DELETING.
import com.stranger.application.domain.ObjectStatus;

// Database entity representing a stored object.
import com.stranger.application.domain.StoredObject;

// Exceptions returned when an object is missing or in an invalid state.
import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.exception.ObjectStateConflictException;

// Checks whether replica-related operations are still active.
import com.stranger.application.repository.ObjectChunkReplicaRepository;

// Handles PostgreSQL operations for stored objects.
import com.stranger.application.repository.StoredObjectRepository;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;


/**
 * Coordinates ownership of distributed and local object deletion.
 *
 * WHY THIS CLASS EXISTS
 *
 * Deleting an object involves more than removing its database record.
 *
 * StoreApp must:
 *
 * 1. Prevent multiple coordinators from deleting the same object.
 * 2. Prevent deletion while upload or replica operations are active.
 * 3. Give the deletion coordinator temporary ownership.
 * 4. Keep that ownership alive while physical deletion is running.
 * 5. Remove database metadata only after physical deletion succeeds.
 *
 * This class manages the database-backed deletion lease.
 *
 * It does NOT physically delete files or chunks.
 * That responsibility belongs to the storage services.
 *
 *
 * WHAT IS A DELETION LEASE?
 *
 * A deletion lease is temporary ownership of an object's
 * deletion operation.
 *
 * Each lease contains:
 *
 * - A unique UUID token identifying its owner.
 * - An expiration time after which another coordinator
 *   may attempt to acquire ownership.
 *
 * A coordinator must prove that it still owns a valid lease
 * before permanently deleting PostgreSQL metadata.
 *
 *
 * TRANSACTIONAL SAFETY
 *
 * The methods that modify deletion ownership use database
 * transactions and lock the object row before changing its state.
 *
 * This prevents concurrent coordinators from independently
 * acquiring or modifying the same object's deletion lease.
 */
@Service
@RequiredArgsConstructor
public class ObjectDeletionCoordinatorService {

    private static final Logger log =
            LoggerFactory.getLogger(ObjectDeletionCoordinatorService.class);


    /*
     * Provides access to stored-object records.
     *
     * The repository also provides findForDeletion(), which locks
     * the object row while a deletion operation is being coordinated.
     */
    private final StoredObjectRepository objectRepository;


    /*
     * Checks whether replica-related operations are still active
     * for the object.
     *
     * Deletion must wait until those operations finish.
     */
    private final ObjectChunkReplicaRepository replicaRepository;

    /*
     * Removes document-index manifests after Qdrant cleanup
     * has been confirmed.
     */
    private final RagObjectDeletionService ragObjectDeletionService;


    /*
     * Maximum time a coordinator can own an object's deletion.
     *
     * The heartbeat service periodically renews this lease
     * while physical deletion is in progress.
     *
     * Default: 30 minutes.
     */
    @Value("${storeapp.deletion.lease-minutes:30}")
    private long deletionLeaseMinutes;


    // ============================================================
    // 1. BEGIN DELETION
    // ============================================================

    /**
     * Attempts to acquire exclusive ownership of an object's deletion.
     *
     * PROCESS
     *
     * 1. Lock and retrieve the object.
     * 2. Reject deletion if an upload is still in progress.
     * 3. Validate the configured lease duration.
     * 4. Check whether another coordinator owns an unexpired lease.
     * 5. Mark the object as DELETING.
     * 6. Check for active replica operations.
     * 7. Generate and save a new lease token.
     *
     * @param objectId ID of the object to delete
     *
     * @return Optional containing the lease token if ownership
     *         was acquired; empty if deletion must be deferred
     *
     * @throws ObjectNotFoundException if the object does not exist
     * @throws ObjectStateConflictException if the object is uploading
     * @throws IllegalStateException if the configured lease duration
     *         is not positive
     */
    @Transactional
    public Optional<UUID> beginDeletion(UUID objectId) {

        /*
         * STEP 1: Retrieve the object while locking its database row.
         *
         * The lock prevents another transaction from concurrently
         * changing the same object's deletion state.
         */
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElseThrow(() -> new ObjectNotFoundException(objectId));


        /*
         * STEP 2: Do not delete an object whose upload is incomplete.
         *
         * An upload might still be writing chunks or updating metadata.
         * Deleting the object during that process could leave inconsistent data.
         */
        if (object.getStatus() == ObjectStatus.UPLOADING) {

            throw new ObjectStateConflictException(
                    "Cannot delete an object while its upload is in progress."
            );
        }


        /*
         * STEP 3: Validate the lease configuration.
         *
         * A zero or negative lease duration would make ownership
         * expire immediately or behave incorrectly.
         */
        if (deletionLeaseMinutes <= 0) {

            throw new IllegalStateException(
                    "Deletion lease duration must be positive."
            );
        }


        // Capture the current time once for consistent lease comparisons.
        Instant now = Instant.now();


        /*
         * STEP 4: Check whether another coordinator already owns deletion.
         *
         * If the existing lease expiration is later than the current time,
         * another coordinator still has valid ownership.
         *
         * Return empty instead of allowing a second deletion operation.
         */
        if (object.getDeletionLeaseUntil() != null
                && object.getDeletionLeaseUntil().isAfter(now)) {

            return Optional.empty();
        }


        /*
         * STEP 5: Mark the object as DELETING.
         *
         * This prevents new replica operations from claiming work
         * for this object.
         *
         * If the object is already DELETING, leave its status unchanged.
         */
        if (object.getStatus() != ObjectStatus.DELETING) {

            object.markDeleting();
        }


        /*
         * Persist the DELETING status while the parent-object lock
         * is still held.
         */
        objectRepository.saveAndFlush(object);


        /*
         * STEP 6: Check whether replica operations are still active.
         *
         * For example, a replica repair worker might already be copying
         * a chunk to another storage node.
         *
         * We must not begin physical deletion while such an operation
         * is still running.
         */
        boolean activeOperations =
                replicaRepository.existsActiveReplicaOperationsForObject(objectId);


        if (activeOperations) {

            log.info(
                    "Deletion deferred for object {}. "
                            + "Active replica operations remain.",
                    objectId
            );


            /*
             * The object remains DELETING, but no deletion lease
             * is acquired yet.
             *
             * The recovery worker can retry after the active operations finish.
             */
            return Optional.empty();
        }


        /*
         * STEP 7: Acquire deletion ownership.
         *
         * Generate a unique token so that future operations can verify
         * which coordinator owns this deletion.
         */
        UUID leaseToken = UUID.randomUUID();


        /*
         * Set the token and expiration time on the object.
         *
         * The coordinator owns deletion until this expiration time,
         * unless it renews the lease.
         */
        object.claimDeletion(
                leaseToken,
                now.plus(Duration.ofMinutes(deletionLeaseMinutes))
        );


        // Persist the newly acquired lease.
        objectRepository.saveAndFlush(object);


        log.info(
                "Deletion claimed for object {}.",
                objectId
        );


        // Return the token to the coordinator that acquired ownership.
        return Optional.of(leaseToken);
    }


    // ============================================================
    // 2. COMPLETE DELETION
    // ============================================================

    /**
     * Permanently removes an object's PostgreSQL metadata.
     *
     * This method must only be called after physical deletion succeeds.
     *
     * Before deleting the database record, it verifies:
     *
     * - The object still exists.
     * - Its status is DELETING.
     * - The supplied token belongs to the current coordinator.
     * - The lease has not expired.
     *
     * @param objectId ID of the object being deleted
     * @param leaseToken token belonging to the coordinator
     *
     * @return true if metadata was deleted; false if ownership
     *         or object state could not be verified
     */
    @Transactional
    public boolean completeDeletion(
            UUID objectId,
            UUID leaseToken
    ) {

        /*
         * Lock the object before checking ownership or deleting metadata.
         *
         * If the object no longer exists, there is nothing to complete.
         */
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElse(null);


        if (object == null) {
            return false;
        }


        /*
         * Only objects in the DELETING state can be permanently removed.
         */
        if (object.getStatus() != ObjectStatus.DELETING) {
            return false;
        }


        /*
         * Verify that this coordinator still owns a valid lease.
         *
         * This protects against an old coordinator attempting to
         * complete deletion after its lease expired or was replaced.
         */
        if (!object.ownsDeletionLease(leaseToken, Instant.now())) {
            return false;
        }


        /*
         * Physical deletion has already succeeded.
         *
         * It is now safe to remove the database record.
         *
         * Document-index manifests have already been explicitly removed
         * after their Qdrant cleanup was confirmed in this transaction.
         */
        /*
         * Explicitly remove document-index manifests before deleting
         * their referenced source object.
         *
         * This method joins the current transaction. If cleanup is
         * incomplete, retain the object and let recovery retry later.
         */
        if (!ragObjectDeletionService.deleteManifestsAfterCleanup(
                object.getOwnerId(),
                objectId
        )) {
            return false;
        }

        objectRepository.delete(object);

        // Execute the deletion SQL before this transaction completes.
        objectRepository.flush();


        log.info(
                "Successfully completed deletion of object {}.",
                objectId
        );


        return true;
    }


    // ============================================================
    // 3. RELEASE DELETION LEASE
    // ============================================================

    /**
     * Releases the deletion lease owned by the supplied token.
     *
     * This is normally called in a finally block so that the lease
     * is released even when physical deletion fails.
     *
     * If physical deletion fails, the object remains DELETING.
     * A recovery worker can then retry the operation.
     *
     * @param objectId ID of the object
     * @param leaseToken token belonging to the coordinator
     *
     * @return true if the lease was released; false if the object
     *         no longer exists or the token does not match
     */
    @Transactional
    public boolean releaseDeletion(
            UUID objectId,
            UUID leaseToken
    ) {

        // Lock the object before modifying its lease.
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElse(null);


        if (object == null) {
            return false;
        }


        /*
         * Never release another coordinator's lease.
         *
         * A stale coordinator must not interfere with a newer owner.
         */
        if (!leaseToken.equals(object.getDeletionLeaseToken())) {
            return false;
        }


        // Clear the current deletion lease from the entity.
        object.releaseDeletionLease();


        // Persist the released lease.
        objectRepository.saveAndFlush(object);


        return true;
    }


    // ============================================================
    // 4. RENEW DELETION LEASE
    // ============================================================

    /**
     * Extends the expiration time of an existing deletion lease.
     *
     * The heartbeat service calls this method periodically while
     * physical deletion is in progress.
     *
     * A lease can only be renewed when:
     *
     * - The object still exists.
     * - The object is DELETING.
     * - The supplied token belongs to the current coordinator.
     * - The existing lease has not expired.
     *
     * @param objectId ID of the object
     * @param leaseToken token belonging to the coordinator
     *
     * @return true if the lease was renewed; false if ownership
     *         could not be verified
     */
    @Transactional
    public boolean renewDeletionLease(
            UUID objectId,
            UUID leaseToken
    ) {

        /*
         * Lock the object before checking or changing its lease.
         */
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElse(null);


        if (object == null) {
            return false;
        }


        // Only objects currently undergoing deletion can renew a lease.
        if (object.getStatus() != ObjectStatus.DELETING) {
            return false;
        }


        Instant now = Instant.now();


        /*
         * Reject renewal if the lease has expired or belongs
         * to a different coordinator.
         */
        if (!object.ownsDeletionLease(leaseToken, now)) {
            return false;
        }


        /*
         * Calculate a new expiration time.
         *
         * Each successful renewal extends ownership by the configured
         * lease duration, starting from the current time.
         */
        Instant newLeaseUntil = now.plus(
                Duration.ofMinutes(deletionLeaseMinutes)
        );


        // Update the expiration time in the entity.
        object.renewDeletionLease(newLeaseUntil);


        // Persist the renewed lease.
        objectRepository.saveAndFlush(object);


        return true;
    }
}