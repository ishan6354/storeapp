package com.stranger.application.service;

import com.stranger.application.api.dto.response.StoredChunkResponse;
import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.UploadPart;
import com.stranger.application.domain.UploadPartId;
import com.stranger.application.domain.UploadSession;
import com.stranger.application.domain.UploadStatus;
import com.stranger.application.exception.InsufficientReplicasException;
import com.stranger.application.exception.ObjectIntegrityException;
import com.stranger.application.repository.UploadPartRepository;
import com.stranger.application.storage.PartStorageService;
import com.stranger.application.storage.StorageNodeClient;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class DistributedChunkStorageService {

    private final UploadSessionService sessionService;
    private final UploadPartRepository uploadPartRepository;
    private final PartStorageService partStorageService;

    private final ChunkPlacementService placementService;
    private final StorageNodeClient storageNodeClient;
    private final DistributedChunkMetadataService metadataService;

    private final StorageNodeProperties nodeProperties;

    public DistributedChunkStorageService(
            UploadSessionService sessionService,
            UploadPartRepository uploadPartRepository,
            PartStorageService partStorageService,
            ChunkPlacementService placementService,
            StorageNodeClient storageNodeClient,
            DistributedChunkMetadataService metadataService,
            StorageNodeProperties nodeProperties
    ) {
        this.sessionService = sessionService;
        this.uploadPartRepository = uploadPartRepository;
        this.partStorageService = partStorageService;
        this.placementService = placementService;
        this.storageNodeClient = storageNodeClient;
        this.metadataService = metadataService;
        this.nodeProperties = nodeProperties;
    }

    public void distributeUploadedPart(
            UUID uploadId,
            int partNumber
    ) throws IOException {

        // Retrieve the upload session to determine which object
        // this uploaded part belongs to.
        UploadSession session = sessionService.getUploadSession(uploadId);

        // Distribution is performed during the completion workflow.
        if (session.getStatus() != UploadStatus.COMPLETING) {
            throw new IllegalStateException(
                    "Upload must be in COMPLETING state before distribution."
            );
        }

        UUID objectId = session.getObjectId();

        // Retrieve the database record containing the uploaded part's
        // actual size and checksum.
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

        // Load the temporary chunk from the coordinator's upload storage.
        // We haven't deleted temporary upload files yet.
        Resource chunkResource = partStorageService.loadPart(
                uploadId,
                partNumber
        );

        // Determine which nodes should store this particular chunk.
        List<StorageNodeProperties.Node> selectedNodes =
                placementService.selectNodesForChunk(
                        objectId,
                        partNumber
                );

        // Persist the logical chunk and its intended replica locations
        // before making any network requests.
        metadataService.prepareChunk(
                objectId,
                partNumber,
                expectedSize,
                expectedChecksum,
                selectedNodes
        );

        int successfulReplicas = 0;

        List<String> failedNodes = new ArrayList<>();

        // Attempt to store the chunk on every selected node.
        for (StorageNodeProperties.Node node : selectedNodes) {


            sessionService.renewCompletionLease(uploadId);

            try {



                // Send the chunk to the selected storage node.
                StoredChunkResponse response = storageNodeClient.storeChunk(
                        node,
                        objectId,
                        partNumber,
                        chunkResource
                );

                // Never trust a successful HTTP response without
                // checking that the stored data matches our source.
                verifyStoredChunk(
                        objectId,
                        partNumber,
                        response,
                        expectedSize,
                        expectedChecksum
                );

                // Record the replica as AVAILABLE only after verification.
                metadataService.markReplicaAvailable(
                        objectId,
                        partNumber,
                        node.id()
                );

                successfulReplicas++;

            } catch (RuntimeException exception) {

                // Record the failed storage attempt.
                metadataService.markReplicaFailed(
                        objectId,
                        partNumber,
                        node.id()
                );

                failedNodes.add(node.id());

            }
        }

        // The chunk is considered successfully distributed only when
        // every required replica has been confirmed.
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
    private void verifyStoredChunk(
            UUID objectId,
            int chunkNumber,
            StoredChunkResponse response,
            long expectedSize,
            String expectedChecksum
    ) {
        if (response == null) {
            throw new ObjectIntegrityException(
                    objectId,
                    "Storage node returned no metadata for chunk " + chunkNumber
            );
        }

        if (response.sizeBytes() != expectedSize) {
            throw new ObjectIntegrityException(
                    objectId,
                    "Size mismatch for chunk " + chunkNumber
            );
        }

        boolean checksumMatches = MessageDigest.isEqual(
                expectedChecksum.getBytes(StandardCharsets.US_ASCII),
                response.checksumSha256().getBytes(StandardCharsets.US_ASCII)
        );

        if (!checksumMatches) {
            throw new ObjectIntegrityException(
                    objectId,
                    "Checksum mismatch for chunk " + chunkNumber
            );
        }
    }
}
