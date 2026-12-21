package com.stranger.application.service;

// Configuration containing the storage-node definitions
// and the required replication factor.
import com.stranger.application.config.StorageNodeProperties;

// Represents the possible availability states of a chunk.
import com.stranger.application.domain.ChunkAvailabilityStatus;

// Represents the current state of a physical chunk replica.
import com.stranger.application.domain.ChunkReplicaStatus;

// Represents a logical chunk belonging to an object.
import com.stranger.application.domain.ObjectChunk;

// Represents a physical replica of a logical chunk.
import com.stranger.application.domain.ObjectChunkReplica;

// Repositories used to retrieve chunk and replica metadata.
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.ObjectChunkRepository;

// Result returned when assessing an individual chunk.

// Lombok generates the constructor for dependency injection.
import com.stranger.application.service.records.ObjectAvailabilityAssessment;
import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;

// Java collections used to organize chunk and replica information.
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;


/**
 * Determines whether distributed chunks and complete objects
 * can currently be retrieved from the storage cluster.
 *
 * StoreApp stores multiple physical copies of each logical chunk.
 * These copies are distributed across different storage nodes.
 *
 * PostgreSQL maintains the expected location and state of every replica.
 * Redis-backed health monitoring provides the current availability
 * information for storage nodes.
 *
 * This service combines that information to determine whether
 * a chunk or complete object is currently available.
 *
 * MAIN RESPONSIBILITIES
 *
 * 1. Assess the availability of an individual chunk.
 * 2. Assess the availability of every chunk belonging to an object.
 * 3. Count healthy and unavailable replicas.
 * 4. Classify chunks using ChunkAvailabilityStatus.
 * 5. Calculate the overall ObjectAvailabilityStatus.
 *
 * AVAILABILITY CLASSIFICATION
 *
 * HEALTHY:
 * The chunk has at least the required number of AVAILABLE
 * replicas on healthy storage nodes.
 *
 * DEGRADED:
 * At least one usable replica exists on a healthy node,
 * but the required replication factor has not been reached.
 *
 * TEMPORARILY_UNAVAILABLE:
 * There are replicas recorded as AVAILABLE, but their
 * storage nodes are currently unhealthy.
 *
 * CONFIRMED_LOSS:
 * Every recorded replica is positively confirmed as
 * MISSING or CORRUPT.
 *
 * NO_VERIFIED_COPY:
 * No usable copy can currently be established, but
 * permanent data loss has not been confirmed.
 *
 * IMPORTANT DISTINCTION
 *
 * This service only assesses availability.
 * It does not download chunks, repair replicas or modify
 * the physical data stored on storage nodes.
 *
 * ReplicaRepairService performs actual repair operations.
 * ReplicaVerificationService checks physical integrity.
 *
 * DATABASE QUERY EFFICIENCY
 *
 * Individual chunk assessment retrieves the replicas
 * belonging to that specific chunk.
 *
 * Complete object assessment retrieves all chunk and replica
 * records in batches and groups replicas by chunk number.
 *
 * This avoids performing a separate replica database query
 * for every individual chunk.
 */
@Service
@RequiredArgsConstructor
public class ChunkAvailabilityService {

    // Retrieves replica metadata for individual chunks or complete objects.
    private final ObjectChunkReplicaRepository replicaRepository;

    // Provides the current health status of configured storage nodes.
    private final StorageNodeHealthMonitor healthMonitor;

    // Contains the required replication factor.
    private final StorageNodeProperties nodeProperties;

    // Retrieves logical chunk metadata belonging to objects.
    private final ObjectChunkRepository chunkRepository;


    // ============================================================
    // INDIVIDUAL CHUNK AVAILABILITY
    // ============================================================

    /**
     * Determines whether one logical chunk has enough usable replicas.
     *
     * The method retrieves all recorded replicas for the specified
     * object and chunk.
     *
     * It also retrieves the currently healthy storage nodes.
     *
     * Both collections are passed to assessChunk(), which contains
     * the shared replica-classification logic.
     *
     * RESULT
     *
     * The returned assessment contains:
     *
     * - The object ID.
     * - The chunk number.
     * - The availability status.
     * - The number of healthy replicas.
     * - The required replication factor.
     * - The healthy replica node IDs.
     * - The unavailable replica node IDs.
     *
     * This method is used by ReplicaRepairWorker to determine
     * whether a chunk has a usable source before attempting repair.
     *
     * @param objectId identifier of the original object
     * @param chunkNumber number of the logical chunk
     * @return availability assessment for the requested chunk
     */
    public ChunkAvailabilityStatus assess(
            UUID objectId,
            int chunkNumber
    ) {

        /*
         * Retrieve every recorded replica belonging to this chunk.
         *
         * This includes replicas with different states:
         * AVAILABLE, MISSING, CORRUPT, FAILED and PENDING.
         *
         * We need all of them to determine the correct
         * availability classification.
         */
        List<ObjectChunkReplica> replicas =
                replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                        objectId,
                        chunkNumber
                );


        /*
         * Retrieve the IDs of currently healthy storage nodes.
         *
         * A replica marked AVAILABLE in PostgreSQL cannot be
         * considered usable if its storage node is currently unhealthy.
         */
        Set<String> healthyNodeIds = healthMonitor.getAvailableNodes()
                .stream()
                .map(StorageNodeProperties.Node::id)
                .collect(Collectors.toSet());


        /*
         * Delegate the actual classification.
         *
         * This is important because assessObject() uses the same
         * method when evaluating each individual chunk.
         *
         * There is now only one implementation of the classification
         * rules, preventing the two assessment paths from drifting apart.
         */
        return assessChunk(
                replicas,
                healthyNodeIds
        );
    }


    // ============================================================
    // COMPLETE OBJECT AVAILABILITY
    // ============================================================

    /**
     * Determines whether an entire distributed object can be reconstructed.
     *
     * An object consists of multiple logical chunks.
     *
     * The complete object can only be reconstructed when every
     * required chunk has at least one usable physical replica.
     *
     * This method:
     *
     * 1. Retrieves all logical chunks belonging to the object.
     * 2. Retrieves all replica records belonging to the object.
     * 3. Groups replicas by chunk number.
     * 4. Retrieves healthy storage-node IDs.
     * 5. Assesses every individual chunk.
     * 6. Counts chunks belonging to each availability category.
     * 7. Calculates the overall object availability status.
     *
     * DATABASE EFFICIENCY
     *
     * Instead of querying PostgreSQL separately for every chunk,
     * all replica records are retrieved in one query.
     *
     * They are then grouped in memory using their chunk numbers.
     *
     * This avoids the N+1 query problem when assessing
     * objects containing many chunks.
     *
     * @param objectId identifier of the distributed object
     * @return availability assessment for the complete object
     * @throws IllegalStateException if the object has no chunk metadata
     */
    public ObjectAvailabilityAssessment assessObject(UUID objectId) {

        /*
         * STEP 1: Retrieve all logical chunks.
         *
         * The repository returns chunks ordered by chunk number.
         *
         * This gives us the complete list of chunks that must
         * be available to reconstruct the original object.
         */
        List<ObjectChunk> chunks =
                chunkRepository.findAllById_ObjectIdOrderById_ChunkNumber(
                        objectId
                );


        /*
         * An active distributed object must have chunk metadata.
         *
         * Without knowing which chunks belong to an object,
         * its availability cannot be assessed.
         */
        if (chunks.isEmpty()) {

            throw new IllegalStateException(
                    "No chunk metadata found for object: " + objectId
            );
        }


        /*
         * STEP 2: Retrieve all replica records for this object.
         *
         * We retrieve them together rather than performing
         * a separate database query for every logical chunk.
         */
        List<ObjectChunkReplica> allReplicas =
                replicaRepository.findAllById_ObjectId(objectId);


        /*
         * STEP 3: Group replicas by their chunk number.
         *
         * Example:
         *
         * Before grouping:
         *
         * Chunk 1 -> Node 1
         * Chunk 2 -> Node 2
         * Chunk 1 -> Node 3
         * Chunk 3 -> Node 1
         * Chunk 2 -> Node 3
         *
         * After grouping:
         *
         * Chunk 1 -> [Node 1, Node 3]
         * Chunk 2 -> [Node 2, Node 3]
         * Chunk 3 -> [Node 1]
         *
         * This allows us to quickly retrieve the replica list
         * corresponding to each logical chunk.
         */
        Map<Integer, List<ObjectChunkReplica>> replicasByChunk =
                allReplicas.stream().collect(
                        Collectors.groupingBy(
                                replica -> replica.getId().getChunkNumber()
                        )
                );


        /*
         * STEP 4: Retrieve healthy node IDs once.
         *
         * Every chunk uses the same current cluster-health information.
         *
         * We avoid querying Redis separately for each chunk.
         */
        Set<String> healthyNodeIds = healthMonitor.getAvailableNodes()
                .stream()
                .map(StorageNodeProperties.Node::id)
                .collect(Collectors.toSet());


        /*
         * STEP 5: Assess every logical chunk.
         *
         * Each chunk receives its own ChunkAvailabilityAssessment.
         */
        List<ChunkAvailabilityStatus> assessments =
                new ArrayList<>(chunks.size());


        for (ObjectChunk chunk : chunks) {

            // Extract the chunk number from its composite database ID.
            int chunkNumber = chunk.getId().getChunkNumber();


            /*
             * Retrieve the replicas belonging to this chunk.
             *
             * An empty list means no replica records are currently
             * available for the requested chunk.
             */
            List<ObjectChunkReplica> replicas =
                    replicasByChunk.getOrDefault(
                            chunkNumber,
                            List.of()
                    );


            /*
             * Classify this chunk using the shared assessment algorithm.
             *
             * The same method is also used by assess(), so both
             * individual and complete-object assessments follow
             * identical availability rules.
             */
            assessments.add(
                    assessChunk(
                            replicas,
                            healthyNodeIds
                    )
            );
        }


        // ============================================================
        // STEP 6: COUNT CHUNKS BY AVAILABILITY CATEGORY
        // ============================================================

        /*
         * Count how many chunks are fully healthy.
         *
         * A healthy chunk has the required replication factor
         * on currently healthy storage nodes.
         */
        int healthyChunks = countChunks(
                assessments,
                ChunkAvailabilityStatus.HEALTHY
        );


        // Count chunks that have some healthy replicas but
        // have not reached their required replication factor.
        int degradedChunks = countChunks(
                assessments,
                ChunkAvailabilityStatus.DEGRADED
        );


        // Count chunks whose recorded copies are on unhealthy nodes.
        int temporarilyUnavailableChunks = countChunks(
                assessments,
                ChunkAvailabilityStatus.TEMPORARILY_UNAVAILABLE
        );


        // Count chunks for which no verified copy is currently established.
        int noVerifiedCopyChunks = countChunks(
                assessments,
                ChunkAvailabilityStatus.NO_VERIFIED_COPY
        );


        // Count chunks whose every recorded replica is confirmed unusable.
        int confirmedLostChunks = countChunks(
                assessments,
                ChunkAvailabilityStatus.CONFIRMED_LOSS
        );


        // ============================================================
        // STEP 7: DETERMINE THE COMPLETE OBJECT STATUS
        // ============================================================

        ObjectAvailabilityStatus objectStatus;


        /*
         * CONFIRMED DATA LOSS HAS THE HIGHEST PRIORITY.
         *
         * Even if every other chunk is perfectly healthy,
         * losing one required chunk makes it impossible
         * to reconstruct the complete original object.
         */
        if (confirmedLostChunks > 0) {

            objectStatus = ObjectAvailabilityStatus.CONFIRMED_LOSS;


            /*
             * TEMPORARY UNAVAILABILITY COMES NEXT.
             *
             * Some chunks may still exist on storage nodes that
             * are currently unreachable.
             *
             * The data may become accessible again when those
             * nodes recover.
             */
        } else if (temporarilyUnavailableChunks > 0) {

            objectStatus =
                    ObjectAvailabilityStatus.TEMPORARILY_UNAVAILABLE;


            /*
             * NO VERIFIED COPY MEANS THE SERVICE CANNOT CURRENTLY
             * ESTABLISH A TRUSTWORTHY SOURCE.
             *
             * Unlike CONFIRMED_LOSS, this does not necessarily
             * prove that the physical data has been permanently lost.
             */
        } else if (noVerifiedCopyChunks > 0) {

            objectStatus = ObjectAvailabilityStatus.NO_VERIFIED_COPY;


            /*
             * DEGRADED MEANS THAT THE OBJECT CAN STILL BE RECONSTRUCTED,
             * BUT ONE OR MORE CHUNKS HAVE FEWER HEALTHY REPLICAS
             * THAN THE CONFIGURED REPLICATION FACTOR.
             */
        } else if (degradedChunks > 0) {

            objectStatus = ObjectAvailabilityStatus.DEGRADED;


            /*
             * All chunks have reached the required replication factor
             * on healthy storage nodes.
             */
        } else {

            objectStatus = ObjectAvailabilityStatus.HEALTHY;
        }


        /*
         * Return both the overall object status and the individual
         * chunk assessments.
         *
         * This allows API clients and other services to understand
         * exactly which chunks affect object availability.
         */
        return new ObjectAvailabilityAssessment(
                objectId,
                objectStatus,
                chunks.size(),
                healthyChunks,
                degradedChunks,
                temporarilyUnavailableChunks,
                noVerifiedCopyChunks,
                confirmedLostChunks
        );
    }


    // ============================================================
    // SHARED CHUNK CLASSIFICATION
    // ============================================================

    /**
     * Classifies one chunk using its recorded replicas and
     * the current health of the storage nodes.
     *
     * This is the single implementation of the replica
     * classification rules used by both public assessment methods.
     * @param replicas all recorded replicas of the chunk
     * @param healthyNodeIds IDs of currently healthy storage nodes
     * @return availability assessment for this chunk
     */
    private ChunkAvailabilityStatus assessChunk(
            List<ObjectChunkReplica> replicas,
            Set<String> healthyNodeIds
    ) {

        // Retrieve the replication factor configured for StoreApp.
        int requiredReplicas = nodeProperties.replicationFactor();

        // Count AVAILABLE replicas hosted on currently healthy nodes.
        long healthyReplicaCount = replicas.stream()
                .filter(replica ->
                        replica.getStatus() == ChunkReplicaStatus.AVAILABLE
                )
                .filter(replica ->
                        healthyNodeIds.contains(replica.getId().getNodeId())
                )
                .count();


       // Count AVAILABLE replicas hosted on currently unhealthy nodes.
        long unavailableReplicaCount = replicas.stream()
                .filter(replica ->
                        replica.getStatus() == ChunkReplicaStatus.AVAILABLE
                )
                .filter(replica ->
                        !healthyNodeIds.contains(replica.getId().getNodeId())
                )
                .count();


        /*
         * STEP 3: Determine whether all recorded replicas
         * have been positively confirmed unusable.
         *
         * An empty replica list must not be treated as confirmed loss.
         *
         * We require:
         *
         * - At least one recorded replica exists.
         * - Every recorded replica is either MISSING or CORRUPT.
         *
         * FAILED, PENDING and other states do not prove
         * that the original data has permanently disappeared.
         */
        boolean allReplicasConfirmedUnusable =
                !replicas.isEmpty()
                        && replicas.stream().allMatch(replica ->
                        replica.getStatus() == ChunkReplicaStatus.MISSING
                                || replica.getStatus() == ChunkReplicaStatus.CORRUPT
                );


        // ============================================================
        // STEP 4: CLASSIFY THE CHUNK
        // ============================================================

        ChunkAvailabilityStatus status;

        // Case 1: Enough healthy replicas exist.
        if (healthyReplicaCount >= requiredReplicas) {

            status = ChunkAvailabilityStatus.HEALTHY;

// Case 2: Some healthy copies exist, but replication is incomplete.
        } else if (healthyReplicaCount > 0) {

            status = ChunkAvailabilityStatus.DEGRADED;

// Case 3: Copies exist, but all are on unhealthy nodes.
        } else if (unavailableReplicaCount > 0) {

            status = ChunkAvailabilityStatus.TEMPORARILY_UNAVAILABLE;

// Case 4: Every recorded copy is confirmed missing or corrupted.
        } else if (allReplicasConfirmedUnusable) {

            status = ChunkAvailabilityStatus.CONFIRMED_LOSS;

// Case 5: No trustworthy copy can currently be established.
        } else {

            status = ChunkAvailabilityStatus.NO_VERIFIED_COPY;
        }

        return status;
    }


    // ============================================================
    // AVAILABILITY COUNTING UTILITY
    // ============================================================

    /**
     * Counts how many chunk assessments belong to a particular status.
     *
     * This helper is used when calculating the overall object status.
     *
     * Example:
     *
     * Total chunks: 5
     *
     * HEALTHY: 3
     * DEGRADED: 2
     *
     * countChunks(assessments, HEALTHY) returns 3.
     *
     * @param assessments individual chunk assessments
     * @param status availability category to count
     * @return number of chunks with the requested status
     */
    private int countChunks(
            List<ChunkAvailabilityStatus> assessments,
            ChunkAvailabilityStatus status
    ){
        return Math.toIntExact(
                assessments.stream()
                        .filter(assessment -> assessment == status)
                        .count()
        );
    }
}