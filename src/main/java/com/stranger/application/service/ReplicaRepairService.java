package com.stranger.application.service;


import com.stranger.application.api.dto.response.StoredChunkResponse;
import com.stranger.application.config.StorageNodeProperties;

import com.stranger.application.domain.ChunkReplicaStatus;
import com.stranger.application.domain.ObjectChunkReplica;

import com.stranger.application.exception.ObjectIntegrityException;
import com.stranger.application.exception.ObjectUnavailableException;

import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.UnderReplicatedChunkProjection;

import com.stranger.application.storage.StorageNodeClient;

import lombok.RequiredArgsConstructor;

import org.springframework.core.io.FileSystemResource;

import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import java.nio.file.Files;
import java.nio.file.Path;

import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ReplicaRepairService {

    private final ObjectChunkReplicaRepository replicaRepository;

    private final StorageNodeClient storageNodeClient;

    private final StorageNodeHealthMonitor healthMonitor;

    private final ChunkPlacementService placementService;

    private final DistributedChunkMetadataService metadataService;

    private final StorageNodeProperties nodeProperties;


    public boolean repairChunk(
            UnderReplicatedChunkProjection chunk
    ) throws IOException {

        UUID objectId = chunk.getObjectId();

        int chunkNumber = chunk.getChunkNumber();

        // 1. Retrieve all recorded replicas for this logical chunk.
        List<ObjectChunkReplica> replicas =
                replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                        objectId,
                        chunkNumber
                );

        // 2. Identify replicas currently marked AVAILABLE.
        List<ObjectChunkReplica> availableReplicas =
                replicas.stream()
                        .filter(replica ->
                                replica.getStatus() == ChunkReplicaStatus.AVAILABLE
                        )
                        .toList();

        // 3. Retrieve nodes that have passed their latest health checks.
        Map<String, StorageNodeProperties.Node> healthyNodes =
                healthMonitor.getAvailableNodes()
                        .stream()
                        .collect(Collectors.toMap(
                                StorageNodeProperties.Node::id,
                                node -> node
                        ));

        // 4. Identify healthy existing replicas that can act as sources.
        List<StorageNodeProperties.Node> sourceNodes =
                availableReplicas.stream()
                        .map(replica ->
                                healthyNodes.get(
                                        replica.getId().getNodeId()
                                )
                        )
                        .filter(node -> node != null)
                        .sorted(Comparator.comparing(
                                StorageNodeProperties.Node::id
                        ))
                        .toList();

        // A repair requires at least one healthy source copy.
        if (sourceNodes.isEmpty()) {

            throw new ObjectUnavailableException(
                    objectId,
                    "No healthy source replica exists for chunk "
                            + chunkNumber
            );
        }

        // 5. Exclude nodes that already have available copies.
        Set<String> existingReplicaNodeIds =
                availableReplicas.stream()
                        .map(replica -> replica.getId().getNodeId())
                        .collect(Collectors.toSet());

        // 6. Select a healthy destination using Rendezvous Hashing.
        StorageNodeProperties.Node targetNode =
                placementService.selectRepairTarget(
                        objectId,
                        chunkNumber,
                        existingReplicaNodeIds
                ).orElse(null);

        // No destination currently available. Leave the chunk for a later pass.
        if (targetNode == null) {
            return false;
        }

        // 7. Claim the repair in PostgreSQL.
        // This operation uses a short database transaction.
        boolean claimed = metadataService.claimReplicaRepair(
                objectId,
                chunkNumber,
                targetNode.id(),
                nodeProperties.replicationFactor()
        );

        // Another worker may already be repairing this chunk,
        // or sufficient replicas may already exist.
        if (!claimed) {
            return false;
        }

        Path temporaryDirectory = null;

        try {

            // 8. Create temporary space for the source chunk.
            temporaryDirectory = Files.createTempDirectory(
                    "storix-repair-"
            );

            Path temporaryChunk = temporaryDirectory.resolve(
                    "chunk-" + chunkNumber + ".bin"
            );

            // 9. Download a verified copy from an existing healthy node.
            downloadVerifiedSource(
                    sourceNodes,
                    objectId,
                    chunkNumber,
                    temporaryChunk,
                    chunk.getSizeBytes(),
                    chunk.getChecksumSha256()
            );

            // 10. Send the verified chunk to the selected destination.
            StoredChunkResponse response = storageNodeClient.storeChunk(
                    targetNode,
                    objectId,
                    chunkNumber,
                    new FileSystemResource(temporaryChunk)
            );

            // 11. Verify the destination's storage confirmation.
            verifyDestinationResponse(
                    objectId,
                    chunkNumber,
                    response,
                    chunk.getSizeBytes(),
                    chunk.getChecksumSha256()
            );

            // 12. Only now mark the new replica AVAILABLE.
            metadataService.markRepairReplicaAvailable(
                    objectId,
                    chunkNumber,
                    targetNode.id()
            );

            return true;

        } catch (IOException | RuntimeException exception) {

            // Record that this repair attempt failed.
            try {

                metadataService.markReplicaFailed(
                        objectId,
                        chunkNumber,
                        targetNode.id()
                );

            } catch (RuntimeException metadataException) {

                exception.addSuppressed(metadataException);
            }

            throw exception;

        } finally {

            // Remove temporary repair data regardless of success or failure.
            if (temporaryDirectory != null) {
                deleteTemporaryDirectory(temporaryDirectory);
            }
        }
    }


    private void downloadVerifiedSource(
            List<StorageNodeProperties.Node> sourceNodes,
            UUID objectId,
            int chunkNumber,
            Path destination,
            long expectedSize,
            String expectedChecksum
    ) throws IOException {

        boolean integrityFailure = false;

        for (StorageNodeProperties.Node sourceNode : sourceNodes) {

            try {

                // Download the chunk into a temporary file.
                try (OutputStream output =
                             Files.newOutputStream(destination)) {

                    storageNodeClient.copyChunkTo(
                            sourceNode,
                            objectId,
                            chunkNumber,
                            output
                    );
                }

                // Verify the downloaded source before using it.
                StoredChunkResponse metadata = calculateMetadata(destination);

                if (metadata.sizeBytes() != expectedSize
                        || !checksumMatches(
                        expectedChecksum,
                        metadata.checksumSha256()
                )) {

                    integrityFailure = true;

                    Files.deleteIfExists(destination);

                    continue;
                }

                // A valid source copy has been found.
                return;

            } catch (IOException | RuntimeException exception) {

                // Try another existing replica if this source is unavailable.
                Files.deleteIfExists(destination);
            }
        }

        if (integrityFailure) {

            throw new ObjectIntegrityException(
                    objectId,
                    "No source replica passed integrity verification for chunk "
                            + chunkNumber
            );
        }

        throw new ObjectUnavailableException(
                objectId,
                "All healthy source nodes failed to provide chunk "
                        + chunkNumber
        );
    }


    private StoredChunkResponse calculateMetadata(
            Path file
    ) throws IOException {

        MessageDigest digest = createSha256Digest();

        long sizeBytes = 0;

        // Calculate actual file size and SHA-256 without loading
        // the entire chunk into memory.
        try (
                InputStream input = Files.newInputStream(file);
                DigestInputStream digestInput =
                        new DigestInputStream(input, digest)
        ) {

            byte[] buffer = new byte[8192];

            int bytesRead;

            while ((bytesRead = digestInput.read(buffer)) != -1) {
                sizeBytes += bytesRead;
            }
        }

        return new StoredChunkResponse(
                sizeBytes,
                HexFormat.of().formatHex(digest.digest())
        );
    }


    private void verifyDestinationResponse(
            UUID objectId,
            int chunkNumber,
            StoredChunkResponse response,
            long expectedSize,
            String expectedChecksum
    ) {

        if (response == null) {
            throw new ObjectIntegrityException(
                    objectId,
                    "Destination returned no metadata for chunk " + chunkNumber
            );
        }

        if (response.sizeBytes() != expectedSize
                || !checksumMatches(
                expectedChecksum,
                response.checksumSha256()
        )) {

            throw new ObjectIntegrityException(
                    objectId,
                    "Destination checksum or size mismatch for chunk "
                            + chunkNumber
            );
        }
    }


    private boolean checksumMatches(
            String expected,
            String actual
    ) {

        if (expected == null || actual == null) {
            return false;
        }

        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.US_ASCII),
                actual.getBytes(StandardCharsets.US_ASCII)
        );
    }


    private MessageDigest createSha256Digest() {

        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {

            throw new IllegalStateException(
                    "SHA-256 algorithm is unavailable.",
                    exception
            );
        }
    }


    private void deleteTemporaryDirectory(Path directory)
            throws IOException {

        if (!Files.exists(directory)) {
            return;
        }

        // Delete files first, followed by their parent directory.
        try (var paths = Files.walk(directory)) {

            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
