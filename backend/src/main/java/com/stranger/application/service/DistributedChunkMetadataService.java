package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.*;
import com.stranger.application.exception.ObjectIntegrityException;
import com.stranger.application.exception.ObjectStateConflictException;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.ObjectChunkRepository;
import com.stranger.application.repository.ReplicaVerificationProjection;
import com.stranger.application.repository.StoredObjectRepository;
import com.stranger.application.repository.UploadSessionRepository;
import com.stranger.application.websocket.dto.UploadProgressEventType;
import com.stranger.application.websocket.event.UploadProgressApplicationEvent;
import com.stranger.application.exception.UploadSessionNotFoundException;
import com.stranger.application.exception.UploadCompletionLeaseLostException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;



/**
 * Manages the database metadata for distributed objects, chunks and replicas.
 *
 * A logical chunk represents one portion of an original file.
 * A replica represents a physical copy of that chunk stored on a node.
 *
 * This service coordinates the database state of both.
 *
 * MAIN RESPONSIBILITIES
 *
 * 1. Create logical chunk records.
 * 2. Prepare replica records before physical storage begins.
 * 3. Record successful and failed replica-storage operations.
 * 4. Coordinate replica repair operations.
 * 5. Coordinate corrupt and excess replica cleanup.
 * 6. Coordinate periodic integrity verification.
 * 7. Manage operation leases so concurrent workers do not interfere.
 *
 * IMPORTANT DISTINCTION
 *
 * This service manages metadata in PostgreSQL.
 * Other services communicate with storage nodes and perform
 * physical chunk operations.
 *
 * CONCURRENCY SAFETY
 *
 * Several workers and potentially multiple coordinator instances
 * can operate on the same object simultaneously.
 *
 * Database locks protect important state transitions.
 * Lease tokens identify which worker currently owns an operation.
 * Lease expiration allows abandoned operations to be recovered.
 *
 * A replica must only be marked AVAILABLE after its physical
 * contents have been successfully stored and verified.
 */

@Service
@RequiredArgsConstructor
public class DistributedChunkMetadataService {

    private final ObjectChunkRepository chunkRepository;
    private final ObjectChunkReplicaRepository replicaRepository;
    private final ApplicationEventPublisher applicationEventPublisher;
    private final StorageNodeProperties nodeProperties;
    private final StoredObjectRepository objectRepository;
    private final UploadSessionRepository sessionRepository;

   // Maximum time a coordinator can own a replica verification lease.
    @Value("${storeapp.verification.lease-minutes:30}")
    private long verificationLeaseMinutes;

    // ============================================================
    // LOGICAL CHUNK CREATION
    // ============================================================

    /*
     * Creates the database record representing a chunk.
     * Also prepares its replica records before physical storage.
     */

    /**
     * Creates logical chunk metadata and prepares replica records.
     *
     * Only the current completion-lease owner may modify upload metadata.
     *
     * Lock order:
     * UPLOAD SESSION -> OBJECT -> CHUNK -> REPLICA
     */
    @Transactional
    public void prepareChunk(
            UUID uploadId,
            UUID completionToken,
            UUID objectId,
            int chunkNumber,
            long sizeBytes,
            String checksumSha256,
            List<StorageNodeProperties.Node> selectedNodes
    ) {

        // Verify and lock the completion session.
        requireUploadCompletionOwnership(
                uploadId,
                completionToken,
                objectId
        );

        // Lock the parent object and ensure it is still being uploaded.
        lockUploadingObject(objectId);

        // Identify the logical chunk.
        ObjectChunkId chunkId = new ObjectChunkId(
                objectId,
                chunkNumber
        );

        // Lock an existing chunk before modifying it.
        ObjectChunk chunk = chunkRepository
                .findForRepair(objectId, chunkNumber)
                .orElse(null);

        if (chunk == null) {

            // Create the chunk while holding the parent object lock.
            chunk = new ObjectChunk(
                    objectId,
                    chunkNumber,
                    sizeBytes,
                    checksumSha256
            );

            chunkRepository.saveAndFlush(chunk);

        } else {

            // Existing chunk metadata must represent identical content.
            if (chunk.getSizeBytes() != sizeBytes
                    || !chunk.getChecksumSha256().equals(checksumSha256)) {

                throw new ObjectIntegrityException(
                        objectId,
                        "Chunk metadata conflicts with an existing chunk."
                );
            }
        }

        // Prepare the replica record for every selected storage node.
        for (StorageNodeProperties.Node node : selectedNodes) {

            ObjectChunkReplica replica = replicaRepository
                    .findForRepairUpdate(
                            objectId,
                            chunkNumber,
                            node.id()
                    )
                    .orElseGet(() -> new ObjectChunkReplica(
                            objectId,
                            chunkNumber,
                            node.id()
                    ));

            // Preserve already available replicas during idempotent retries.
            if (replica.getStatus() != ChunkReplicaStatus.AVAILABLE) {
                replica.markPending();
            }

            replicaRepository.save(replica);
        }

        // Flush replica metadata before completing the transaction.
        replicaRepository.flush();
    }
    // ============================================================
    // INITIAL REPLICA STORAGE
    // ============================================================

    /*
     * Records whether a storage node successfully stored a replica.
     * Publishes upload-progress events when appropriate.
     */


    @Transactional
    public boolean markReplicaVerified(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {

        // Lock the parent object.
        if (lockObjectForReplicaFinalization(objectId) == null) {
            return false;
        }

        // Lock the logical chunk.
        if (chunkRepository.findForRepair(objectId, chunkNumber).isEmpty()) {
            return false;
        }

        // Lock the replica.
        ObjectChunkReplica replica = replicaRepository
                .findForRepairUpdate(objectId, chunkNumber, nodeId)
                .orElse(null);

        if (replica == null) {
            return false;
        }

        // Only AVAILABLE replicas can be verified.
        if (replica.getStatus() != ChunkReplicaStatus.AVAILABLE) {
            return false;
        }

        // Verify that the current coordinator owns the lease.
        if (!replica.ownsVerificationLease(leaseToken, Instant.now())) {
            return false;
        }

        replica.markVerified();

        replicaRepository.saveAndFlush(replica);

        return true;
    }


    /**
     * Records successful physical verification without releasing
     * the verification lease.
     *
     * This is used by corrupt-replica cleanup. The lease must remain
     * active until the damaged replica has been physically removed.
     */
    @Transactional
    public boolean markReplicaVerifiedForCorruptCleanup(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {

        // Lock the parent object.
        if (lockObjectForReplicaFinalization(objectId) == null) {
            return false;
        }

        // Lock the logical chunk.
        if (chunkRepository.findForRepair(objectId, chunkNumber).isEmpty()) {
            return false;
        }

        // Lock the replica being verified.
        ObjectChunkReplica replica = replicaRepository
                .findForRepairUpdate(objectId, chunkNumber, nodeId)
                .orElse(null);

        if (replica == null
                || replica.getStatus() != ChunkReplicaStatus.AVAILABLE) {
            return false;
        }

        // Verify current lease ownership.
        if (!replica.ownsVerificationLease(leaseToken, Instant.now())) {
            return false;
        }

        // Record verification without releasing its protection lease.
        replica.markVerifiedAndRetainLease();

        replicaRepository.saveAndFlush(replica);

        return true;
    }


    /**
     * Marks a physical replica AVAILABLE after successful storage
     * and integrity verification.
     *
     * The current completion lease must still belong to this caller.
     */
    @Transactional
    public void markReplicaAvailable(
            UUID uploadId,
            UUID completionToken,
            UUID objectId,
            int chunkNumber,
            String nodeId
    ) {

        // Lock the session and verify the current completion owner.
        requireUploadCompletionOwnership(
                uploadId,
                completionToken,
                objectId
        );

        // Lock the parent object.
        lockUploadingObject(objectId);

        // Lock the logical chunk.
        ObjectChunk chunk = chunkRepository
                .findForRepair(objectId, chunkNumber)
                .orElseThrow(() -> new IllegalStateException(
                        "Chunk metadata was not found."
                ));

        // Lock the physical replica.
        ObjectChunkReplica replica = replicaRepository
                .findForRepairUpdate(objectId, chunkNumber, nodeId)
                .orElseThrow(() -> new IllegalStateException(
                        "Replica metadata was not found."
                ));

        // Avoid publishing duplicate events for an AVAILABLE replica.
        boolean newlyAvailable =
                replica.getStatus() != ChunkReplicaStatus.AVAILABLE;

        // Count available replicas before changing this replica.
        long availableBefore = replicaRepository
                .findAllById_ObjectIdAndId_ChunkNumber(objectId, chunkNumber)
                .stream()
                .filter(existing ->
                        existing.getStatus() == ChunkReplicaStatus.AVAILABLE
                )
                .count();

        // Record successful physical storage.
        replica.markAvailable();

        replicaRepository.saveAndFlush(replica);

        // Retrieve the updated number of available replicas.
        long availableAfter = replicaRepository
                .findAllById_ObjectIdAndId_ChunkNumber(objectId, chunkNumber)
                .stream()
                .filter(existing ->
                        existing.getStatus() == ChunkReplicaStatus.AVAILABLE
                )
                .count();

        int successfulReplicas = Math.toIntExact(availableAfter);
        int requiredReplicas = nodeProperties.replicationFactor();

        // Publish an event only when this replica newly becomes AVAILABLE.
        if (newlyAvailable) {

            applicationEventPublisher.publishEvent(
                    new UploadProgressApplicationEvent(
                            uploadId,
                            UploadProgressEventType.REPLICA_STORED,
                            chunkNumber,
                            null,
                            null,
                            successfulReplicas,
                            requiredReplicas,
                            "Chunk replica stored on " + nodeId
                    )
            );
        }

        // Detect the transition to the required replication factor.
        if (availableBefore < requiredReplicas
                && availableAfter >= requiredReplicas) {

            applicationEventPublisher.publishEvent(
                    new UploadProgressApplicationEvent(
                            uploadId,
                            UploadProgressEventType.CHUNK_DISTRIBUTED,
                            chunkNumber,
                            null,
                            null,
                            successfulReplicas,
                            requiredReplicas,
                            "Chunk successfully distributed across storage nodes."
                    )
            );
        }
    }

    /**
     * Records a failed physical replica-storage attempt.
     *
     * A stale completion worker cannot modify replica metadata.
     */
    @Transactional
    public void markReplicaFailed(
            UUID uploadId,
            UUID completionToken,
            UUID objectId,
            int chunkNumber,
            String nodeId
    ) {

        // Lock the session and verify the current completion owner.
        requireUploadCompletionOwnership(
                uploadId,
                completionToken,
                objectId
        );

        // Lock the parent object.
        lockUploadingObject(objectId);

        // Lock the logical chunk.
        chunkRepository.findForRepair(objectId, chunkNumber)
                .orElseThrow(() -> new IllegalStateException(
                        "Chunk metadata was not found."
                ));

        // Lock the physical replica.
        ObjectChunkReplica replica = replicaRepository
                .findForRepairUpdate(objectId, chunkNumber, nodeId)
                .orElseThrow(() -> new IllegalStateException(
                        "Replica metadata was not found."
                ));

        // Record that this storage attempt did not succeed.
        replica.markFailed();

        replicaRepository.saveAndFlush(replica);
    }


    /**
     * Locks the upload session and verifies that the supplied token
     * belongs to its current, unexpired completion attempt.
     *
     * The session lock must be acquired before the object lock.
     */
    private void requireUploadCompletionOwnership(
            UUID uploadId,
            UUID expectedToken,
            UUID objectId
    ) {

        UploadSession session = sessionRepository
                .findForCompletion(uploadId)
                .orElseThrow(
                        () -> new UploadSessionNotFoundException(uploadId)
                );

        boolean validStatus =
                session.getStatus() == UploadStatus.COMPLETING;

        boolean validToken =
                expectedToken != null
                        && expectedToken.equals(
                        session.getCompletionLeaseToken()
                );

        boolean validExpiration =
                session.getCompletionLeaseUntil() != null
                        && session.getCompletionLeaseUntil()
                        .isAfter(Instant.now());

        if (!validStatus || !validToken || !validExpiration) {

            throw new UploadCompletionLeaseLostException(
                    "The completion operation no longer owns an active lease."
            );
        }

        // Prevent a completion token from being used against another object.
        if (!session.getObjectId().equals(objectId)) {

            throw new ObjectStateConflictException(
                    "Upload session does not belong to the specified object."
            );
        }
    }


    /**
     * Locks an object and verifies that it is still UPLOADING.
     *
     * This parent lock serializes metadata creation for chunks and replicas
     * belonging to the same object.
     */
    private void lockUploadingObject(UUID objectId) {

        StoredObject object = objectRepository
                .findForUploadCompletion(objectId)
                .orElseThrow(() -> new IllegalStateException(
                        "Upload object was not found: " + objectId
                ));

        if (object.getStatus() != ObjectStatus.UPLOADING) {

            throw new ObjectStateConflictException(
                    "Object is no longer in UPLOADING state."
            );
        }
    }


    // ============================================================
    // REPLICA REPAIR AND REPAIR LEASE MANAGEMENT
    // ============================================================

    /*
     * Controls ownership of repair operations.
     * Only the current lease owner can finalize a repair.
     */


    @Transactional
    public Optional<UUID> claimReplicaRepair(
            UUID objectId,
            int chunkNumber,
            String targetNodeId,
            Set<String> healthyNodeIds,
            int requiredReplicas,
            Instant leaseUntil
    ) {


        // Lock the parent object before claiming a replica repair.
        // This coordinates repair claims with object deletion.
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElseThrow(() -> new IllegalStateException(
                        "Object was not found: " + objectId
                ));

        // Only active objects can undergo replica repair.
        // Once deletion begins, no new repair operation should start.
        if (object.getStatus() != ObjectStatus.ACTIVE) {
            return Optional.empty();
        }

        // Acquire an exclusive lock on the logical chunk.
        // This prevents competing coordinators from claiming repairs simultaneously.
        chunkRepository.findForRepair(objectId, chunkNumber)
                .orElseThrow(() -> new IllegalStateException(
                        "Logical chunk was not found."
                ));

        // The destination must currently be reported as healthy.
        if (!healthyNodeIds.contains(targetNodeId)) {
            return Optional.empty();
        }

        // Retrieve all physical copies of this chunk.
        List<ObjectChunkReplica> replicas =
                replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                        objectId,
                        chunkNumber
                );

        // Count only AVAILABLE replicas hosted on healthy storage nodes.
        long healthyAvailableReplicas = replicas.stream()
                .filter(replica ->
                        replica.getStatus() == ChunkReplicaStatus.AVAILABLE
                )
                .filter(replica ->
                        healthyNodeIds.contains(replica.getId().getNodeId())
                )
                .count();

        // Another operation may already have restored the required
        // number of replicas on healthy storage nodes.
        if (healthyAvailableReplicas >= requiredReplicas) {
            return Optional.empty();
        }

        Instant now = Instant.now();

        // Check whether another coordinator currently owns an active repair.
        boolean activeRepairExists = replicas.stream()
                .anyMatch(replica ->
                        replica.getStatus() == ChunkReplicaStatus.PENDING
                                && replica.getRepairLeaseUntil() != null
                                && replica.getRepairLeaseUntil().isAfter(now)
                );

        if (activeRepairExists) {
            return Optional.empty();
        }

        // Identify the destination replica.
        ObjectChunkReplicaId replicaId = new ObjectChunkReplicaId(
                objectId,
                chunkNumber,
                targetNodeId
        );

        ObjectChunkReplica replica = replicaRepository.findById(replicaId)
                .orElseGet(() -> new ObjectChunkReplica(
                        objectId,
                        chunkNumber,
                        targetNodeId
                ));

        // An already available copy doesn't need repair.
        if (replica.getStatus() == ChunkReplicaStatus.AVAILABLE) {
            return Optional.empty();
        }

        // Do not start repair while another operation owns this replica.
        if (hasActiveOperationLease(replica, Instant.now())) {
            return Optional.empty();
        }

        // Generate a unique token for this particular repair operation.
        UUID leaseToken = UUID.randomUUID();

        // Claim the repair using its expiration time and unique token.
        // This also clears any previous verification lease.
        replica.markRepairPending(leaseUntil, leaseToken);

        replicaRepository.saveAndFlush(replica);

        // Return the ownership token to the repair service.
        return Optional.of(leaseToken);
    }


    @Transactional
    public void markRepairReplicaAvailable(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {

        // Confirm that this operation still owns the repair.
        ObjectChunkReplica replica = getOwnedRepair(
                objectId,
                chunkNumber,
                nodeId,
                leaseToken
        );

        // Mark the verified destination copy as available.
        replica.markAvailable();

        replicaRepository.saveAndFlush(replica);
    }
    @Transactional
    public void markRepairReplicaFailed(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {

        // Lock the parent object first.
        if (lockObjectForReplicaFinalization(objectId) == null) {
            return;
        }

        // Lock the logical chunk.
        if (chunkRepository.findForRepair(objectId, chunkNumber).isEmpty()) {
            return;
        }

        // Lock the replica.
        ObjectChunkReplica replica = replicaRepository
                .findForRepairUpdate(objectId, chunkNumber, nodeId)
                .orElse(null);

        if (replica == null) {
            return;
        }

        Instant now = Instant.now();

        // Only the current repair owner can finalize the failure.
        if (replica.getStatus() != ChunkReplicaStatus.PENDING
                || !Objects.equals(
                leaseToken,
                replica.getRepairLeaseToken()
        )
                || replica.getRepairLeaseUntil() == null
                || !replica.getRepairLeaseUntil().isAfter(now)) {

            return;
        }

        replica.markFailed();

        replicaRepository.saveAndFlush(replica);
    }


    @Transactional
    public boolean markRepairReplicaCorrupt(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {

        // Lock the parent object first.
        if (lockObjectForReplicaFinalization(objectId) == null) {
            return false;
        }

        // Lock the logical chunk.
        if (chunkRepository.findForRepair(objectId, chunkNumber).isEmpty()) {
            return false;
        }

        // Lock the individual replica.
        ObjectChunkReplica replica = replicaRepository
                .findForRepairUpdate(objectId, chunkNumber, nodeId)
                .orElse(null);

        if (replica == null) {
            return false;
        }

        Instant now = Instant.now();

        // Verify current ownership and lease expiration.
        if (replica.getStatus() != ChunkReplicaStatus.PENDING
                || !Objects.equals(
                leaseToken,
                replica.getRepairLeaseToken()
        )
                || replica.getRepairLeaseUntil() == null
                || !replica.getRepairLeaseUntil().isAfter(now)) {

            return false;
        }

        // Transition into the corrupt-replica cleanup lifecycle.
        replica.markCorrupt();

        replicaRepository.saveAndFlush(replica);

        return true;
    }



    @Transactional
    public boolean markCorruptReplicaCleaned(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {

        // Lock the parent object.
        if (lockObjectForReplicaFinalization(objectId) == null) {
            return false;
        }

        // Lock the logical chunk.
        if (chunkRepository.findForRepair(objectId, chunkNumber).isEmpty()) {
            return false;
        }

        // Lock the individual replica.
        ObjectChunkReplica replica = replicaRepository
                .findForRepairUpdate(objectId, chunkNumber, nodeId)
                .orElse(null);

        if (replica == null) {
            return false;
        }

        if (replica.getStatus() != ChunkReplicaStatus.CORRUPT) {
            return false;
        }

        // Verify current cleanup ownership.
        if (!replica.ownsCleanup(leaseToken, Instant.now())) {
            return false;
        }

        // Record successful physical cleanup.
        replica.markMissing();

        replicaRepository.saveAndFlush(replica);

        return true;
    }


    /**
     * Finds healthy AVAILABLE replicas that could protect a corrupt
     * replica from being the final recoverable physical copy.
     *
     * This query only discovers candidates. Each candidate must still
     * acquire a verification lease and pass physical checksum and
     * size verification before cleanup is allowed.
     */
    @Transactional(readOnly = true)
    public List<ReplicaVerificationProjection>
    findAvailableReplicasForCorruptCleanup(
            UUID objectId,
            int chunkNumber,
            String excludedNodeId,
            List<String> healthyNodeIds
    ) {

        if (healthyNodeIds == null || healthyNodeIds.isEmpty()) {
            return List.of();
        }

        return replicaRepository.findAvailableReplicasForCorruptCleanup(
                objectId,
                chunkNumber,
                excludedNodeId,
                healthyNodeIds
        );
    }


    @Transactional
    public Optional<UUID> claimCorruptReplicaCleanup(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            String verifiedNodeId,
            UUID verifiedLeaseToken,
            Instant leaseUntil
    ) {

        // Lock the parent object before claiming physical cleanup.
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElse(null);

        // Objects undergoing deletion cannot start new cleanup operations.
        if (object == null || object.getStatus() != ObjectStatus.ACTIVE) {
            return Optional.empty();
        }

        Instant now = Instant.now();

        // Validate the requested cleanup lease expiration.
        if (leaseUntil == null || !leaseUntil.isAfter(now)) {
            throw new IllegalArgumentException(
                    "Cleanup lease expiration must be in the future."
            );
        }

        // The verified copy must be a different physical replica.
        if (verifiedNodeId == null
                || verifiedNodeId.isBlank()
                || verifiedNodeId.equals(nodeId)
                || verifiedLeaseToken == null) {
            return Optional.empty();
        }

        // Lock the logical chunk before either replica.
        if (chunkRepository.findForRepair(objectId, chunkNumber).isEmpty()) {
            return Optional.empty();
        }

        /*
         * Lock the verified alternate replica first.
         *
         * Its verification lease protects the physical data while
         * the corrupt replica is being removed.
         */
        ObjectChunkReplica verifiedReplica = replicaRepository
                .findForRepairUpdate(
                        objectId,
                        chunkNumber,
                        verifiedNodeId
                )
                .orElse(null);

        if (verifiedReplica == null
                || verifiedReplica.getStatus() != ChunkReplicaStatus.AVAILABLE
                || !verifiedReplica.ownsVerifiedVerificationLease(
                        verifiedLeaseToken,
                        Instant.now()
                )) {
            return Optional.empty();
        }

        // Lock the corrupt replica before attempting physical cleanup.
        ObjectChunkReplica replica = replicaRepository
                .findForRepairUpdate(objectId, chunkNumber, nodeId)
                .orElse(null);

        if (replica == null) {
            return Optional.empty();
        }

        // Only confirmed corrupted replicas can be cleaned.
        if (replica.getStatus() != ChunkReplicaStatus.CORRUPT) {
            return Optional.empty();
        }

        // Do not claim cleanup while another operation owns this replica.
        if (hasActiveOperationLease(replica, now)) {
            return Optional.empty();
        }

        // Generate a unique ownership token.
        UUID leaseToken = UUID.randomUUID();

        // Atomically claim the generic cleanup lease.
        boolean claimed = replica.tryClaimCleanup(leaseToken, leaseUntil);

        if (!claimed) {
            return Optional.empty();
        }

        replicaRepository.saveAndFlush(replica);

        return Optional.of(leaseToken);
    }

    // ============================================================
    // EXCESS REPLICA CLEANUP
    // ============================================================

    /*
     * Ensures that unnecessary replicas are removed only when
     * the preferred placement and required replication factor
     * remain satisfied.
     */

    @Transactional
    public Optional<UUID> claimExcessReplicaCleanup(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            Set<String> healthyNodeIds,
            Set<String> preferredNodeIds,
            int replicationFactor,
            Instant leaseUntil
    ) {

        // Validate the placement information supplied by the cleanup service.
        if (healthyNodeIds == null
                || preferredNodeIds == null
                || replicationFactor < 1
                || preferredNodeIds.size() != replicationFactor) {
            throw new IllegalArgumentException(
                    "Invalid replica placement information."
            );
        }

        // Lock the parent object before claiming physical cleanup.
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElse(null);

        // Objects undergoing deletion cannot start new cleanup operations.
        if (object == null || object.getStatus() != ObjectStatus.ACTIVE) {
            return Optional.empty();
        }

        Instant now = Instant.now();

        // Validate the requested cleanup lease expiration.
        if (leaseUntil == null || !leaseUntil.isAfter(now)) {
            throw new IllegalArgumentException(
                    "Cleanup lease expiration must be in the future."
            );
        }

        // Lock the logical chunk so competing repair and cleanup claims
        // cannot make decisions using the same outdated replica state.
        if (chunkRepository.findForRepair(objectId, chunkNumber).isEmpty()) {
            return Optional.empty();
        }

        // Lock the specific replica before attempting cleanup.
        ObjectChunkReplica replica = replicaRepository
                .findForRepairUpdate(objectId, chunkNumber, nodeId)
                .orElse(null);

        if (replica == null) {
            return Optional.empty();
        }

        // Only AVAILABLE replicas can be removed by excess cleanup.
        if (replica.getStatus() != ChunkReplicaStatus.AVAILABLE) {
            return Optional.empty();
        }

        // Never remove a replica from a preferred placement node.
        if (preferredNodeIds.contains(nodeId)) {
            return Optional.empty();
        }

        // The candidate node must still be healthy.
        if (!healthyNodeIds.contains(nodeId)) {
            return Optional.empty();
        }

        // Load the current replica state while holding the chunk lock.
        List<ObjectChunkReplica> chunkReplicas = replicaRepository
                .findAllById_ObjectIdAndId_ChunkNumber(objectId, chunkNumber);



        // Do not remove a replica while another replica of this chunk
// is undergoing integrity verification.
        boolean activeVerificationExists = chunkReplicas.stream()
                .filter(existing ->
                        existing.getStatus() == ChunkReplicaStatus.AVAILABLE
                )
                .anyMatch(existing ->
                        existing.getVerificationLeaseToken() != null
                                && existing.getVerificationLeaseUntil() != null
                                && existing.getVerificationLeaseUntil().isAfter(now)
                );

        if (activeVerificationExists) {
            return Optional.empty();
        }

        // Count distinct AVAILABLE replicas on currently healthy nodes.
        Set<String> availableHealthyNodeIds = chunkReplicas.stream()
                .filter(existing ->
                        existing.getStatus() == ChunkReplicaStatus.AVAILABLE
                )
                .map(existing -> existing.getId().getNodeId())
                .filter(healthyNodeIds::contains)
                .collect(java.util.stream.Collectors.toSet());

        // Every preferred node must have a healthy AVAILABLE replica.
        if (!availableHealthyNodeIds.containsAll(preferredNodeIds)) {
            return Optional.empty();
        }

        // There must still be more healthy AVAILABLE replicas than required.
        if (availableHealthyNodeIds.size() <= replicationFactor) {
            return Optional.empty();
        }

        // Permit only one excess-replica cleanup for this chunk at a time.
        boolean anotherCleanupActive = chunkReplicas.stream()
                .filter(existing ->
                        !existing.getId().getNodeId().equals(nodeId)
                )
                .anyMatch(existing ->
                        existing.getCleanupLeaseToken() != null
                                && existing.getCleanupLeaseUntil() != null
                                && existing.getCleanupLeaseUntil().isAfter(now)
                );

        if (anotherCleanupActive) {
            return Optional.empty();
        }

        // Do not interfere with an active repair, verification,
        // or cleanup operation on the candidate replica.
        if (hasActiveOperationLease(replica, now)) {
            return Optional.empty();
        }

        // Generate a unique ownership token.
        UUID leaseToken = UUID.randomUUID();

        // Claim the generic cleanup lease.
        boolean claimed = replica.tryClaimCleanup(leaseToken, leaseUntil);

        if (!claimed) {
            return Optional.empty();
        }

        replicaRepository.saveAndFlush(replica);

        return Optional.of(leaseToken);
    }

    @Transactional
    public void markExcessReplicaCleaned(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {
        // Lock the parent object to coordinate with object deletion.
        if (lockObjectForReplicaFinalization(objectId) == null) {
            return;
        }

        // Lock the logical chunk before updating replica metadata.
        // This preserves the same lock order as the claim operations.
        if (chunkRepository.findForRepair(objectId, chunkNumber).isEmpty()) {
            return;
        }

        // Lock the replica before updating its metadata.
        ObjectChunkReplica replica = replicaRepository
                .findForRepairUpdate(objectId, chunkNumber, nodeId)
                .orElse(null);

        if (replica == null) {
            return;
        }

        // Confirm that the replica is still AVAILABLE.
        if (replica.getStatus() != ChunkReplicaStatus.AVAILABLE) {
            throw new IllegalStateException(
                    "Cannot mark excess replica as cleaned because it is not AVAILABLE."
            );
        }

        // Ensure this coordinator still owns an active cleanup lease.
        if (!replica.ownsCleanup(leaseToken, Instant.now())) {
            throw new IllegalStateException(
                    "Cleanup lease is missing, expired, or owned by another coordinator."
            );
        }

        // Mark the physical replica as missing after successful deletion.
        // This also clears its cleanup lease.
        replica.markMissing();

        replicaRepository.saveAndFlush(replica);
    }
    @Transactional
    public void releaseExcessReplicaCleanup(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {

        /*
         * STEP 1: Lock the parent object.
         *
         * We deliberately do not require the object to be ACTIVE.
         *
         * Releasing an existing cleanup lease must remain possible
         * even when deletion has started.
         */
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElse(null);

        if (object == null) {
            return;
        }


        /*
         * STEP 2: Lock the logical chunk.
         *
         * Maintain the established locking order:
         *
         * OBJECT -> CHUNK -> REPLICA
         */
        if (chunkRepository.findForRepair(objectId, chunkNumber).isEmpty()) {
            return;
        }


        /*
         * STEP 3: Lock the individual replica.
         */
        ObjectChunkReplica replica = replicaRepository
                .findForRepairUpdate(objectId, chunkNumber, nodeId)
                .orElse(null);

        if (replica == null) {
            return;
        }


        /*
         * STEP 4: Verify ownership.
         *
         * Never release a cleanup lease belonging to another coordinator.
         */
        if (leaseToken == null
                || !leaseToken.equals(replica.getCleanupLeaseToken())) {
            return;
        }


        /*
         * STEP 5: Release this coordinator's cleanup lease.
         */
        replica.releaseCleanup();


        // Persist the updated cleanup ownership state.
        replicaRepository.saveAndFlush(replica);
    }

    @Transactional
    public boolean releaseCorruptReplicaCleanup(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {

        /*
         * STEP 1: Validate the supplied ownership token.
         */
        if (leaseToken == null) {
            return false;
        }


        /*
         * STEP 2: Lock the parent object.
         *
         * Do not reject DELETING objects here.
         *
         * Lease release is necessary even when deletion is underway.
         */
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElse(null);

        if (object == null) {
            return false;
        }


        /*
         * STEP 3: Lock the logical chunk.
         */
        if (chunkRepository.findForRepair(objectId, chunkNumber).isEmpty()) {
            return false;
        }


        /*
         * STEP 4: Lock the individual replica.
         */
        ObjectChunkReplica replica = replicaRepository
                .findForRepairUpdate(objectId, chunkNumber, nodeId)
                .orElse(null);

        if (replica == null) {
            return false;
        }


        /*
         * STEP 5: Verify ownership.
         *
         * A coordinator cannot release another coordinator's lease.
         */
        if (!leaseToken.equals(replica.getCleanupLeaseToken())) {
            return false;
        }


        /*
         * STEP 6: Release the cleanup lease.
         */
        replica.releaseCleanup();


        // Persist the updated ownership state.
        replicaRepository.saveAndFlush(replica);

        return true;
    }


    // ============================================================
    // REPAIR LEASE RENEWAL AND RECOVERY
    // ============================================================

    /*
     * Extends valid repair leases and recovers abandoned
     * repair operations whose leases have expired.
     */

    @Transactional
    public void
    renewRepairLease(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken,
            Instant newLeaseUntil
    ) {

        /*
         * STEP 1: Lock the parent object.
         *
         * This is essential because deletion coordination also locks
         * the parent object before examining replica-operation leases.
         *
         * Both operations must use the same locking order.
         */
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElseThrow(() -> new ObjectStateConflictException(
                        "Cannot renew repair lease because the object no longer exists."
                ));


        /*
         * STEP 2: Validate the parent object's lifecycle.
         *
         * Existing repair operations may continue while deletion
         * is DEFERRED.
         *
         * However, a repair must not renew its lease after another
         * coordinator has acquired deletion ownership.
         */
        if (object.getStatus() != ObjectStatus.ACTIVE
                && object.getStatus() != ObjectStatus.DELETING) {

            throw new ObjectStateConflictException(
                    "Cannot renew repair lease because the object is no longer available."
            );
        }


        /*
         * STEP 3: Lock the logical chunk.
         *
         * This maintains the application's established lock ordering:
         *
         * OBJECT -> CHUNK -> REPLICA
         *
         * It also coordinates renewal with other operations involving
         * the same logical chunk.
         */
        chunkRepository.findForRepair(objectId, chunkNumber)
                .orElseThrow(() -> new ObjectStateConflictException(
                        "Cannot renew repair lease because the logical chunk no longer exists."
                ));


        /*
         * STEP 4: Lock the individual replica.
         *
         * The replica lock protects its repair status and ownership token.
         */
        ObjectChunkReplica replica = replicaRepository.findForRepairUpdate(
                        objectId,
                        chunkNumber,
                        nodeId
                )
                .orElseThrow(() -> new ObjectStateConflictException(
                        "Repair replica metadata was not found."
                ));


        // Capture the current time after acquiring the database locks.
        Instant now = Instant.now();


        /*
         * STEP 5: Check whether deletion currently owns the object.
         *
         * DELETING without an active deletion lease means deletion
         * was deferred and existing operations may still finish.
         *
         * An unexpired deletion lease means another coordinator
         * has already acquired exclusive deletion ownership.
         */
        boolean deletionLeaseActive =
                object.getDeletionLeaseToken() != null
                        && object.getDeletionLeaseUntil() != null
                        && object.getDeletionLeaseUntil().isAfter(now);


        if (deletionLeaseActive) {

            throw new ObjectStateConflictException(
                    "Cannot renew repair lease because deletion owns the object."
            );
        }


        /*
         * STEP 6: Verify the repair lease ownership.
         *
         * Only the coordinator holding the current repair token
         * may renew this operation.
         */
        if (replica.getStatus() != ChunkReplicaStatus.PENDING
                || !Objects.equals(
                leaseToken,
                replica.getRepairLeaseToken()
        )) {

            throw new ObjectStateConflictException(
                    "Cannot renew lease. This operation no longer owns the repair."
            );
        }


        /*
         * STEP 7: Reject an already expired repair lease.
         *
         * A coordinator cannot reclaim ownership simply by renewing
         * an expired lease.
         */
        if (replica.getRepairLeaseUntil() == null
                || !replica.getRepairLeaseUntil().isAfter(now)) {

            throw new ObjectStateConflictException(
                    "Cannot renew an expired repair lease."
            );
        }


        /*
         * STEP 8: Validate the requested expiration time.
         */
        if (newLeaseUntil == null || !newLeaseUntil.isAfter(now)) {

            throw new IllegalArgumentException(
                    "New repair lease expiration must be in the future."
            );
        }


        /*
         * STEP 9: Extend the existing repair lease.
         *
         * The ownership token remains unchanged.
         */
        replica.renewRepairLease(newLeaseUntil);


        // Persist the updated lease before committing the transaction.
        replicaRepository.saveAndFlush(replica);
    }

    private ObjectChunkReplica getOwnedRepair(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {

        /*
         * STEP 1: Lock the parent object.
         *
         * This coordinates repair finalization with deletion.
         */
        if (lockObjectForReplicaFinalization(objectId) == null) {

            throw new ObjectStateConflictException(
                    "Cannot finalize repair because deletion owns the object."
            );
        }


        /*
         * STEP 2: Lock the logical chunk.
         */
        if (chunkRepository.findForRepair(objectId, chunkNumber).isEmpty()) {

            throw new ObjectStateConflictException(
                    "The logical chunk is no longer available."
            );
        }


        /*
         * STEP 3: Lock the individual replica.
         */
        ObjectChunkReplica replica = replicaRepository.findForRepairUpdate(
                        objectId,
                        chunkNumber,
                        nodeId
                )
                .orElseThrow(() -> new IllegalStateException(
                        "Repair replica metadata was not found."
                ));


        Instant now = Instant.now();


        // STEP 4: Verify repair ownership.
        if (replica.getStatus() != ChunkReplicaStatus.PENDING
                || !Objects.equals(
                leaseToken,
                replica.getRepairLeaseToken()
        )) {

            throw new ObjectStateConflictException(
                    "This repair operation no longer owns the replica."
            );
        }


        // STEP 5: Reject expired repair ownership.
        if (replica.getRepairLeaseUntil() == null
                || !replica.getRepairLeaseUntil().isAfter(now)) {

            throw new ObjectStateConflictException(
                    "The repair lease has expired."
            );
        }


        return replica;
    }

    /**
     * Recovers abandoned replica operations.
     *
     * This method handles:
     *
     * 1. PENDING replicas whose repair leases have expired.
     * 2. PENDING replicas with NULL repair leases whose parent objects
     *    have already reached ACTIVE and DISTRIBUTED status.
     *
     * The second case handles abandoned replica records left behind
     * after a coordinator crashes during upload completion.
     *
     * IMPORTANT:
     *
     * We acquire locks in this order:
     *
     * Object -> Chunk -> Replica
     *
     * This matches the normal replica-repair claim workflow.
     *
     * A replica is marked FAILED rather than AVAILABLE because its
     * physical contents have not been confirmed.
     *
     * A subsequent repair attempt can then claim the FAILED replica.
     *
     * @param batchSize maximum number of candidates processed
     * @return number of recovered replicas
     */
    @Transactional
    public int recoverExpiredRepairClaims(int batchSize) {

        // Reject invalid batch sizes.
        if (batchSize < 1) {
            throw new IllegalArgumentException(
                    "Batch size must be greater than zero."
            );
        }

        // Capture one timestamp for the initial candidate query.
        Instant now = Instant.now();

        /*
         * Retrieve expired repair claims and abandoned NULL-lease
         * replicas belonging to completed distributed objects.
         */
        List<ObjectChunkReplica> abandonedReplicas =
                replicaRepository.findAbandonedPendingReplicas(
                        now,
                        batchSize
                );

        int recoveredCount = 0;

        for (ObjectChunkReplica candidate : abandonedReplicas) {

            ObjectChunkReplicaId id = candidate.getId();

            /*
             * STEP 1: Lock the parent object.
             *
             * Repair operations and deletion operations both coordinate
             * through this object-level lock.
             */
            StoredObject object = objectRepository
                    .findForDeletion(id.getObjectId())
                    .orElse(null);

            // Ignore deleted or otherwise unavailable objects.
            if (object == null) {
                continue;
            }

            /*
             * Only completed distributed objects can contain abandoned
             * initial replica records that are safe to recover.
             */
            if (object.getStatus() != ObjectStatus.ACTIVE
                    || object.getStorageMode() != StorageMode.DISTRIBUTED) {
                continue;
            }

            /*
             * STEP 2: Lock the logical chunk.
             *
             * This preserves the same lock order used by repair claims.
             */
            if (chunkRepository.findForRepair(
                    id.getObjectId(),
                    id.getChunkNumber()
            ).isEmpty()) {
                continue;
            }

            /*
             * STEP 3: Lock the physical replica.
             *
             * Another coordinator may have renewed its lease or completed
             * the operation since the initial candidate query.
             */
            ObjectChunkReplica replica = replicaRepository
                    .findForRepairUpdate(
                            id.getObjectId(),
                            id.getChunkNumber(),
                            id.getNodeId()
                    )
                    .orElse(null);

            if (replica == null) {
                continue;
            }

            Instant currentTime = Instant.now();

            // The replica must still be PENDING.
            if (replica.getStatus() != ChunkReplicaStatus.PENDING) {
                continue;
            }

            /*
             * A concurrent coordinator might have renewed the repair lease
             * after the initial candidate query.
             *
             * Never recover a replica with an active lease.
             *
             * A NULL lease is also eligible here because the parent object
             * has been rechecked and is ACTIVE and DISTRIBUTED.
             */
            Instant leaseUntil = replica.getRepairLeaseUntil();

            if (leaseUntil != null && leaseUntil.isAfter(currentTime)) {
                continue;
            }

            /*
             * The replica is now confirmed to be abandoned:
             *
             * - Its lease has expired, or
             * - It has no lease and belongs to a completed distributed object.
             *
             * Mark it FAILED so that a future repair can claim it.
             */
            replica.markFailed();

            replicaRepository.save(replica);

            recoveredCount++;
        }

        // Persist all state changes before the transaction commits.
        replicaRepository.flush();

        return recoveredCount;
    }


    // ============================================================
    // REPLICA INTEGRITY VERIFICATION
    // ============================================================

    /*
     * Records the results of periodic replica verification.
     * Also manages verification ownership and lease renewal.
     */

    @Transactional
    public boolean markReplicaMissing(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {


        // Lock the parent object before changing replica metadata.
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElse(null);

        // Ignore verification results if the object is no longer active.
        if (lockObjectForReplicaFinalization(objectId) == null) {
            return false;
        }

        // Lock the logical chunk before changing its replica state.
        if (chunkRepository.findForRepair(objectId, chunkNumber).isEmpty()) {
            return false;
        }

        // Lock the replica before changing its state.
        ObjectChunkReplica replica = replicaRepository
                .findForRepairUpdate(objectId, chunkNumber, nodeId)
                .orElse(null);

        if (replica == null) {
            return false;
        }

        // Only AVAILABLE replicas can be marked missing.
        if (replica.getStatus() != ChunkReplicaStatus.AVAILABLE) {
            return false;
        }

        // Verify that this coordinator still owns an unexpired lease.
        if (!replica.ownsVerificationLease(leaseToken, Instant.now())) {
            return false;
        }

        replica.markMissing();

        return true;
    }

    @Transactional
    public boolean markReplicaCorrupt(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {

        // Lock the parent object before changing replica metadata.
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElse(null);

        // Ignore verification results if the object is no longer active.
        if (lockObjectForReplicaFinalization(objectId) == null) {
            return false;
        }

        // Lock the logical chunk before changing its replica state.
        if (chunkRepository.findForRepair(objectId, chunkNumber).isEmpty()) {
            return false;
        }

        ObjectChunkReplica replica = replicaRepository
                .findForRepairUpdate(objectId, chunkNumber, nodeId)
                .orElse(null);

        if (replica == null) {
            return false;
        }

        if (replica.getStatus() != ChunkReplicaStatus.AVAILABLE) {
            return false;
        }

        // Reject verification results from expired or different owners.
        if (!replica.ownsVerificationLease(leaseToken, Instant.now())) {
            return false;
        }

        replica.markCorrupt();

        return true;
    }
    @Transactional
    public Optional<UUID> beginReplicaVerification(
            UUID objectId,
            int chunkNumber,
            String nodeId
    ) {

        // Lock the parent object before claiming verification.
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElse(null);

        // Only ACTIVE objects can undergo replica verification.
        if (object == null || object.getStatus() != ObjectStatus.ACTIVE) {
            return Optional.empty();
        }

        // Lock the logical chunk before checking leases across its replicas.
        // This coordinates verification claims with excess-replica cleanup.
        if (chunkRepository.findForRepair(objectId, chunkNumber).isEmpty()) {
            return Optional.empty();
        }

        Instant now = Instant.now();

        // Retrieve all replicas belonging to this logical chunk.
        List<ObjectChunkReplica> chunkReplicas =
                replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                        objectId,
                        chunkNumber
                );

        // An excess-cleanup operation may be physically deleting another
        // replica of this chunk. Do not start verification during that operation.
        boolean activeExcessCleanupExists = chunkReplicas.stream()
                .filter(existing ->
                        existing.getStatus() == ChunkReplicaStatus.AVAILABLE
                )
                .anyMatch(existing ->
                        existing.getCleanupLeaseToken() != null
                                && existing.getCleanupLeaseUntil() != null
                                && existing.getCleanupLeaseUntil().isAfter(now)
                );

        if (activeExcessCleanupExists) {
            return Optional.empty();
        }

        // Lock the replica so only one coordinator can claim it.
        ObjectChunkReplica replica = replicaRepository
                .findForRepairUpdate(objectId, chunkNumber, nodeId)
                .orElse(null);

        if (replica == null) {
            return Optional.empty();
        }

        // Only AVAILABLE replicas can undergo verification.
        if (replica.getStatus() != ChunkReplicaStatus.AVAILABLE) {
            return Optional.empty();
        }

        // Do not verify a replica while repair or cleanup is operating on it.
        if (hasActiveOperationLease(replica, Instant.now())) {
            return Optional.empty();
        }

        // Do not take over an active verification lease.
        if (replica.getVerificationLeaseUntil() != null
                && replica.getVerificationLeaseUntil().isAfter(now)) {
            return Optional.empty();
        }

        // Validate the configured lease duration.
        if (verificationLeaseMinutes <= 0) {
            throw new IllegalStateException(
                    "Verification lease duration must be positive."
            );
        }

        // Generate a unique verification ownership token.
        UUID leaseToken = UUID.randomUUID();

        // Establish the verification lease.
        replica.claimVerification(
                leaseToken,
                now.plusSeconds(verificationLeaseMinutes * 60)
        );

        // Persist the claim before network communication begins.
        replicaRepository.saveAndFlush(replica);

        return Optional.of(leaseToken);
    }

    @Transactional
    public boolean releaseReplicaVerification(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {

        ObjectChunkReplica replica = replicaRepository
                .findForRepairUpdate(objectId, chunkNumber, nodeId)
                .orElse(null);

        if (replica == null) {
            return false;
        }

        // Do not release another coordinator's lease.
        if (!leaseToken.equals(replica.getVerificationLeaseToken())) {
            return false;
        }

        replica.releaseVerificationLease();

        return true;
    }

    @Transactional
    public boolean renewReplicaVerificationLease(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            UUID leaseToken
    ) {

        /*
         * STEP 1: Lock the parent object.
         *
         * This coordinates verification renewal with deletion.
         *
         * Both operations must acquire the parent-object lock first.
         */
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElse(null);


        // The parent object must still exist.
        if (object == null) {
            return false;
        }


        /*
         * STEP 2: Validate the object's lifecycle.
         *
         * ACTIVE objects can undergo verification.
         *
         * DELETING objects can still have existing verification
         * operations finishing when deletion is deferred.
         */
        if (object.getStatus() != ObjectStatus.ACTIVE
                && object.getStatus() != ObjectStatus.DELETING) {

            return false;
        }


        /*
         * STEP 3: Lock the logical chunk.
         *
         * Preserve the established lock ordering:
         *
         * OBJECT -> CHUNK -> REPLICA
         */
        if (chunkRepository.findForRepair(objectId, chunkNumber).isEmpty()) {
            return false;
        }


        /*
         * STEP 4: Lock the individual replica.
         */
        ObjectChunkReplica replica = replicaRepository
                .findForRepairUpdate(objectId, chunkNumber, nodeId)
                .orElse(null);


        if (replica == null) {
            return false;
        }


        // Capture the current time after acquiring the database locks.
        Instant now = Instant.now();


        /*
         * STEP 5: Check whether deletion currently owns the object.
         *
         * Existing verification can continue when deletion is deferred.
         *
         * It cannot renew its lease after deletion acquires
         * an active deletion lease.
         */
        boolean deletionLeaseActive =
                object.getDeletionLeaseToken() != null
                        && object.getDeletionLeaseUntil() != null
                        && object.getDeletionLeaseUntil().isAfter(now);


        if (deletionLeaseActive) {
            return false;
        }


        /*
         * STEP 6: Only AVAILABLE replicas can undergo verification.
         */
        if (replica.getStatus() != ChunkReplicaStatus.AVAILABLE) {
            return false;
        }


        /*
         * STEP 7: Verify that the current coordinator still owns
         * an unexpired verification lease.
         */
        if (!replica.ownsVerificationLease(leaseToken, now)) {
            return false;
        }


        /*
         * STEP 8: Validate the configured lease duration.
         */
        if (verificationLeaseMinutes <= 0) {

            throw new IllegalStateException(
                    "Verification lease duration must be positive."
            );
        }


        /*
         * STEP 9: Calculate the new expiration time.
         */
        Instant newLeaseUntil = now.plusSeconds(
                verificationLeaseMinutes * 60
        );


        /*
         * STEP 10: Extend the existing verification lease.
         *
         * The ownership token remains unchanged.
         */
        replica.renewVerificationLease(newLeaseUntil);


        // Persist the updated lease.
        replicaRepository.saveAndFlush(replica);


        return true;
    }



    // ============================================================
    // SHARED LEASE UTILITIES
    // ============================================================

    /*
     * Determines whether another operation currently owns
     * the replica through an unexpired lease.
     */
    private boolean hasActiveOperationLease(
            ObjectChunkReplica replica,
            Instant now
    ) {

        // Check whether a repair worker currently owns this replica.
        boolean repairActive =
                replica.getRepairLeaseToken() != null
                        && replica.getRepairLeaseUntil() != null
                        && replica.getRepairLeaseUntil().isAfter(now);

        // Check whether a verification worker currently owns this replica.
        boolean verificationActive =
                replica.getVerificationLeaseToken() != null
                        && replica.getVerificationLeaseUntil() != null
                        && replica.getVerificationLeaseUntil().isAfter(now);

        // Check whether a cleanup worker currently owns this replica.
        boolean cleanupActive =
                replica.getCleanupLeaseToken() != null
                        && replica.getCleanupLeaseUntil() != null
                        && replica.getCleanupLeaseUntil().isAfter(now);

        return repairActive || verificationActive || cleanupActive;
    }
    /**
     * Locks the parent object before a replica operation is finalized.
     *
     * An existing operation may finish while deletion is deferred.
     * However, it must not modify replica metadata after another
     * coordinator acquires an active deletion lease.
     *
     * Returns null when:
     * - The object no longer exists.
     * - The object is neither ACTIVE nor DELETING.
     * - Another coordinator currently owns deletion.
     *
     * IMPORTANT:
     *
     * This method must be called from an active transaction.
     */
    private StoredObject lockObjectForReplicaFinalization(UUID objectId) {

        // Acquire the parent-object lock first.
        StoredObject object = objectRepository
                .findForDeletion(objectId)
                .orElse(null);

        if (object == null) {
            return null;
        }

        // Only ACTIVE and DELETING objects can have existing replica operations.
        if (object.getStatus() != ObjectStatus.ACTIVE
                && object.getStatus() != ObjectStatus.DELETING) {

            return null;
        }

        Instant now = Instant.now();

        // Check whether another coordinator owns a valid deletion lease.
        boolean deletionLeaseActive =
                object.getDeletionLeaseToken() != null
                        && object.getDeletionLeaseUntil() != null
                        && object.getDeletionLeaseUntil().isAfter(now);

        if (deletionLeaseActive) {
            return null;
        }

        return object;
    }
}
