package com.stranger.application.service;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.exception.ObjectNotFoundException;
import com.stranger.application.exception.ObjectStateConflictException;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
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

@Service
@RequiredArgsConstructor
public class ObjectDeletionCoordinatorService {

    private final StoredObjectRepository objectRepository;

    private static final Logger log =
            LoggerFactory.getLogger(ObjectDeletionCoordinatorService.class);

    private final ObjectChunkReplicaRepository replicaRepository;

    // Maximum time a coordinator can own an object deletion.
    @Value("${storeapp.deletion.lease-minutes:30}")
    private long deletionLeaseMinutes;


    @Transactional
    public Optional<UUID> beginDeletion(UUID objectId) {

        // Lock the object before checking its deletion state.
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElseThrow(() -> new ObjectNotFoundException(objectId));

        // An object cannot be deleted while its upload is in progress.
        if (object.getStatus() == ObjectStatus.UPLOADING) {
            throw new ObjectStateConflictException(
                    "Cannot delete an object while its upload is in progress."
            );
        }

        // Validate the configured lease duration.
        if (deletionLeaseMinutes <= 0) {
            throw new IllegalStateException(
                    "Deletion lease duration must be positive."
            );
        }

        Instant now = Instant.now();

        // Another coordinator may already own deletion.
        if (object.getDeletionLeaseUntil() != null
                && object.getDeletionLeaseUntil().isAfter(now)) {
            return Optional.empty();
        }

        // Stop new replica operations from claiming this object.
        if (object.getStatus() != ObjectStatus.DELETING) {
            object.markDeleting();
        }

        // Persist the status while retaining the parent-object lock.
        objectRepository.saveAndFlush(object);

        // Check whether previously claimed replica operations are still active.
        boolean activeOperations =
                replicaRepository.existsActiveReplicaOperationsForObject(objectId);

        if (activeOperations) {

            log.info(
                    "Deletion deferred for object {}. "
                            + "Active replica operations remain.",
                    objectId
            );

            // Leave the object DELETING without acquiring a deletion lease.
            // Automatic recovery can retry after the operations finish.
            return Optional.empty();
        }

        // No active replica operations remain. Acquire deletion ownership.
        UUID leaseToken = UUID.randomUUID();

        object.claimDeletion(
                leaseToken,
                now.plus(Duration.ofMinutes(deletionLeaseMinutes))
        );

        objectRepository.saveAndFlush(object);

        log.info(
                "Deletion claimed for object {}.",
                objectId
        );

        return Optional.of(leaseToken);
    }


    @Transactional
    public boolean completeDeletion(
            UUID objectId,
            UUID leaseToken
    ) {

        // Lock the object before attempting metadata removal.
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElse(null);

        if (object == null) {
            return false;
        }

        // Only DELETING objects can be permanently removed.
        if (object.getStatus() != ObjectStatus.DELETING) {
            return false;
        }

        // Ensure this coordinator still owns an unexpired lease.
        if (!object.ownsDeletionLease(leaseToken, Instant.now())) {
            return false;
        }

        // Remove PostgreSQL metadata only after physical deletion succeeds.
        objectRepository.delete(object);
        objectRepository.flush();

        log.info(
                "Successfully completed deletion of object {}.",
                objectId
        );

        return true;
    }


    @Transactional
    public boolean releaseDeletion(
            UUID objectId,
            UUID leaseToken
    ) {

        // Lock the object before releasing its lease.
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElse(null);

        if (object == null) {
            return false;
        }

        // Never release another coordinator's lease.
        if (!leaseToken.equals(object.getDeletionLeaseToken())) {
            return false;
        }

        object.releaseDeletionLease();

        objectRepository.saveAndFlush(object);

        return true;
    }

    @Transactional
    public boolean renewDeletionLease(
            UUID objectId,
            UUID leaseToken
    ) {

        // Lock the object before checking its deletion lease.
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElse(null);

        if (object == null) {
            return false;
        }

        // Only objects undergoing deletion can renew deletion leases.
        if (object.getStatus() != ObjectStatus.DELETING) {
            return false;
        }

        Instant now = Instant.now();

        // Reject expired leases or requests from another coordinator.
        if (!object.ownsDeletionLease(leaseToken, now)) {
            return false;
        }

        // Extend the current deletion lease.
        Instant newLeaseUntil = now.plus(
                Duration.ofMinutes(deletionLeaseMinutes)
        );

        object.renewDeletionLease(newLeaseUntil);

        // Persist the renewed lease.
        objectRepository.saveAndFlush(object);

        return true;
    }
}