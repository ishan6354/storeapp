package com.stranger.application.service;

// Contains the response returned by a storage node after storing a chunk.
import com.stranger.application.api.dto.response.StoredChunkResponse;

// Contains the configuration of all storage nodes and replication settings.
import com.stranger.application.config.StorageNodeProperties;

// Domain classes representing uploaded data.
import com.stranger.application.domain.UploadPart;
import com.stranger.application.domain.UploadPartId;
import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;

// Exceptions describing failures during distributed storage.
import com.stranger.application.exception.InsufficientReplicasException;
import com.stranger.application.exception.ObjectIntegrityException;

// Provides access to uploaded-part metadata in PostgreSQL.
import com.stranger.application.exception.UploadCompletionLeaseLostException;
import com.stranger.application.repository.UploadPartRepository;

// Handles temporary uploaded files.
import com.stranger.application.storage.PartStorageService;

// Sends HTTP requests to individual storage nodes.
import com.stranger.application.storage.StorageNodeClient;

// Lombok generates a constructor for the required dependencies.
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

// Java utilities.
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;


/**
 * Coordinates the distribution of uploaded file parts across storage nodes.
 *
 * A file uploaded through StoreApp is divided into smaller parts.
 * During upload completion, each part becomes a logical chunk.
 *
 * This service is responsible for:
 *
 * 1. Retrieving the uploaded part.
 * 2. Selecting the storage nodes that should receive it.
 * 3. Creating the corresponding chunk and replica metadata.
 * 4. Sending the chunk to each selected storage node.
 * 5. Verifying the size and checksum returned by each node.
 * 6. Updating replica metadata after successful verification.
 *
 * IMPORTANT:
 *
 * This service does not directly access the storage-node filesystem.
 * StorageNodeClient handles communication with individual nodes.
 *
 * DistributedChunkMetadataService handles the database records.
 */
@Service
@RequiredArgsConstructor
public class DistributedChunkStorageService {

    // Retrieves upload-session information and renews completion leases.
    private final UploadSessionService sessionService;

    // Retrieves the database record for each uploaded part.
    private final UploadPartRepository uploadPartRepository;

    // Reads temporary uploaded parts from coordinator storage.
    private final PartStorageService partStorageService;

    // Selects appropriate storage nodes for each chunk.
    private final ChunkPlacementService placementService;

    // Communicates with storage nodes through HTTP.
    private final StorageNodeClient storageNodeClient;

    // Creates and updates logical chunk and replica metadata.
    private final DistributedChunkMetadataService metadataService;

    // Contains storage-node configuration and the required replication factor.
    private final StorageNodeProperties nodeProperties;

    /**
     * Distributes one uploaded part across its selected storage nodes.
     *
     * The method is called by UploadCompletionService after the client
     * has successfully uploaded all required parts.
     *
     * Each uploaded part becomes one logical chunk.
     *
     * For example:
     *
     *     Upload part 1 -> Chunk 1
     *     Upload part 2 -> Chunk 2
     *     Upload part 3 -> Chunk 3
     *
     * The chunk is considered successfully distributed only when
     * the required number of storage nodes have stored and verified it.
     *
     * @param uploadId identifier of the upload session
     * @param partNumber number of the uploaded part to distribute
     * @throws IOException if the temporary uploaded part cannot be read
     * @throws InsufficientReplicasException if too few replicas are stored
     */
    public void distributeUploadedPart(
            UUID uploadId,
            UUID completionToken,
            int partNumber
    ) throws IOException {

        /*
         * STEP 1: Retrieve the upload session.
         *
         * The session tells us which object this uploaded part belongs to.
         */
        UploadSession session = sessionService.getUploadSession(uploadId);

        /*
         * Distribution is allowed only during the completion workflow.
         *
         * This prevents an ordinary IN_PROGRESS upload from distributing
         * incomplete data.
         */
        if (session.getStatus() != UploadStatus.COMPLETING) {

            throw new IllegalStateException(
                    "Upload must be in COMPLETING state before distribution."
            );
        }

        // Retrieve the identifier of the object being uploaded.
        UUID objectId = session.getObjectId();


        /*
         * STEP 2: Retrieve the uploaded part's database metadata.
         *
         * The metadata contains:
         *
         * - The actual size of the uploaded part.
         * - Its SHA-256 checksum.
         *
         * We use this information later to verify the copies stored
         * on the storage nodes.
         */
        UploadPartId partId = new UploadPartId(
                uploadId,
                partNumber
        );

        UploadPart uploadedPart = uploadPartRepository.findById(partId)
                .orElseThrow(() -> new IllegalStateException(
                        "Uploaded part metadata was not found."
                ));

        long expectedSize = uploadedPart.getSizeBytes();
        String expectedChecksum = uploadedPart.getChecksumSha256();


        /*
         * STEP 3: Load the temporary uploaded part.
         *
         * The file is still present in coordinator storage.
         *
         * We must not delete temporary parts until the entire
         * distributed upload has been successfully finalized.
         *
         * Resource represents the file without loading all of its
         * contents into application memory.
         */
        Resource chunkResource = partStorageService.loadPart(
                uploadId,
                partNumber
        );


        /*
         * STEP 4: Select the storage nodes.
         *
         * ChunkPlacementService selects healthy nodes using
         * deterministic placement.
         *
         * The number of selected nodes is based on the configured
         * replication factor.
         *
         * For a replication factor of 2, two distinct nodes are selected.
         */
        List<StorageNodeProperties.Node> selectedNodes =
                placementService.selectNodesForChunk(
                        objectId,
                        partNumber
                );


        /*
         * STEP 5: Prepare the database metadata.
         *
         * Before sending network requests, record:
         *
         * - The logical chunk.
         * - Its expected size.
         * - Its expected checksum.
         * - The intended replica locations.
         *
         * The replica records are initially marked PENDING.
         *
         * They become AVAILABLE only after physical storage
         * and integrity verification succeed.
         */
        metadataService.prepareChunk(
                uploadId,
                completionToken,
                objectId,
                partNumber,
                expectedSize,
                expectedChecksum,
                selectedNodes
        );


        /*
         * Track how many replicas have been successfully stored.
         *
         * We cannot assume a storage node succeeded merely because
         * it was selected.
         */
        int successfulReplicas = 0;

        // Keep the identifiers of nodes where storage attempts failed.
        List<String> failedNodes = new ArrayList<>();


        /*
         * STEP 6: Store the chunk on every selected node.
         *
         * Each node receives the same original chunk.
         *
         * A failed node does not immediately stop the entire operation.
         * We attempt the remaining selected nodes as well.
         */
        for (StorageNodeProperties.Node node : selectedNodes) {

            /*
             * Renew the completion lease before starting another
             * potentially long-running storage operation.
             *
             * This helps prevent another coordinator from taking over
             * an upload that is still being processed.
             */
            sessionService.renewCompletionLease(
                    uploadId,
                    completionToken
            );

            try {

                /*
                 * Send the chunk to the selected storage node.
                 *
                 * StorageNodeClient handles the HTTP communication
                 * and returns metadata about the stored chunk.
                 */
                StoredChunkResponse response = storageNodeClient.storeChunk(
                        node,
                        objectId,
                        partNumber,
                        chunkResource
                );


                /*
                 * STEP 7: Verify the storage-node response.
                 *
                 * A successful HTTP response alone is not sufficient.
                 *
                 * We must confirm that the node stored exactly the
                 * expected number of bytes and returned the expected
                 * SHA-256 checksum.
                 */
                verifyStoredChunk(
                        objectId,
                        partNumber,
                        response,
                        expectedSize,
                        expectedChecksum
                );


                /*
                 * STEP 8: Mark this replica AVAILABLE.
                 *
                 * This database update happens only after the physical
                 * chunk has been stored and its metadata verified.
                 */
                metadataService.markReplicaAvailable(
                        uploadId,
                        completionToken,
                        objectId,
                        partNumber,
                        node.id()
                );


                // Count this replica only after all verification succeeds.
                successfulReplicas++;

            } catch (UploadCompletionLeaseLostException exception) {

                // Ownership loss is not a storage-node failure.
                // Do not mark the replica failed using a stale token.
                throw exception;

            } catch (RuntimeException exception) {

                // Record the failed attempt only if this worker still owns
                // the completion lease.
                metadataService.markReplicaFailed(
                        uploadId,
                        completionToken,
                        objectId,
                        partNumber,
                        node.id()
                );

                failedNodes.add(node.id());
            }
        }


        /*
         * STEP 9: Enforce the replication requirement.
         *
         * Example:
         *
         * Required replication factor = 2
         *
         * 2 successful replicas -> success
         * 1 successful replica  -> failure
         * 0 successful replicas -> failure
         *
         * The object must not be finalized unless every chunk
         * reaches the required replication factor.
         */
        if (successfulReplicas < nodeProperties.replicationFactor()) {

            throw new InsufficientReplicasException(
                    objectId,
                    partNumber,
                    nodeProperties.replicationFactor(),
                    successfulReplicas,
                    failedNodes
            );
        }
    }


    /**
     * Verifies the metadata returned by a storage node.
     *
     * We compare the stored chunk against the original uploaded part.
     *
     * Two properties must match:
     *
     * 1. Size: the number of stored bytes must be correct.
     * 2. SHA-256: the stored content must be identical to the source.
     *
     * If either property differs, the replica must not be marked AVAILABLE.
     *
     * @param objectId identifier of the original object
     * @param chunkNumber number of the logical chunk
     * @param response metadata returned by the storage node
     * @param expectedSize expected number of bytes
     * @param expectedChecksum expected SHA-256 checksum
     */
    private void verifyStoredChunk(
            UUID objectId,
            int chunkNumber,
            StoredChunkResponse response,
            long expectedSize,
            String expectedChecksum
    ) {

        // A missing response cannot be treated as successful storage.
        if (response == null) {

            throw new ObjectIntegrityException(
                    objectId,
                    "Storage node returned no metadata for chunk " + chunkNumber
            );
        }


        // First verify that the number of stored bytes is correct.
        if (response.sizeBytes() != expectedSize) {

            throw new ObjectIntegrityException(
                    objectId,
                    "Size mismatch for chunk " + chunkNumber
            );
        }


        /*
         * Compare the expected and returned SHA-256 checksums.
         *
         * Both checksums are hexadecimal strings, so ASCII encoding
         * converts their characters into bytes for comparison.
         *
         * MessageDigest.isEqual performs the comparison without
         * stopping at the first mismatching byte.
         */
        boolean checksumMatches = MessageDigest.isEqual(
                expectedChecksum.getBytes(StandardCharsets.US_ASCII),
                response.checksumSha256().getBytes(StandardCharsets.US_ASCII)
        );


        // Reject the replica if its content checksum differs.
        if (!checksumMatches) {

            throw new ObjectIntegrityException(
                    objectId,
                    "Checksum mismatch for chunk " + chunkNumber
            );
        }
    }
}