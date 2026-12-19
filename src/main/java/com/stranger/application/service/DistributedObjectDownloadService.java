package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.ChunkReplicaStatus;
import com.stranger.application.domain.ObjectChunk;
import com.stranger.application.domain.ObjectChunkReplica;
import com.stranger.application.domain.StoredObject;
import com.stranger.application.exception.ObjectIntegrityException;
import com.stranger.application.exception.ObjectUnavailableException;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.ObjectChunkRepository;
import com.stranger.application.storage.DeleteOnCloseResource;
import com.stranger.application.storage.StorageNodeClient;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
public class DistributedObjectDownloadService {

    private final ObjectChunkRepository chunkRepository;
    private final ObjectChunkReplicaRepository replicaRepository;

    private final StorageNodeClient storageNodeClient;
    private final StorageNodeProperties nodeProperties;

    public DistributedObjectDownloadService(
            ObjectChunkRepository chunkRepository,
            ObjectChunkReplicaRepository replicaRepository,
            StorageNodeClient storageNodeClient,
            StorageNodeProperties nodeProperties
    ) {
        this.chunkRepository = chunkRepository;
        this.replicaRepository = replicaRepository;
        this.storageNodeClient = storageNodeClient;
        this.nodeProperties = nodeProperties;
    }

    public Resource download(StoredObject object) throws IOException {

        UUID objectId = object.getId();

        // Retrieve the logical chunks in their original order.
        List<ObjectChunk> chunks =
                chunkRepository.findAllById_ObjectIdOrderById_ChunkNumberAsc(
                        objectId
                );

        if (chunks.isEmpty()) {
            throw new ObjectUnavailableException(
                    objectId,
                    "No chunk metadata was found."
            );
        }

        // Create a temporary directory for the assembled object.
        Path temporaryDirectory =
                Files.createTempDirectory("storix-download-");

        Path assembledFile =
                temporaryDirectory.resolve("object.bin");

        boolean resourceCreated = false;

        try {

            MessageDigest objectDigest = createSha256Digest();

            long totalBytes = 0;

            try (
                    OutputStream fileOutput =
                            Files.newOutputStream(assembledFile);

                    DigestOutputStream objectOutput =
                            new DigestOutputStream(fileOutput, objectDigest)
            ) {

                int expectedChunkNumber = 1;

                for (ObjectChunk chunk : chunks) {

                    // Ensure chunks are assembled in the correct order.
                    int chunkNumber = chunk.getId().getChunkNumber();

                    if (chunkNumber != expectedChunkNumber) {
                        throw new ObjectIntegrityException(
                                objectId,
                                "Missing or incorrectly ordered chunk: "
                                        + expectedChunkNumber
                        );
                    }

                    expectedChunkNumber++;

                    // Retrieve one verified physical copy of this chunk.
                    Path verifiedChunk = downloadVerifiedChunk(
                            objectId,
                            chunk,
                            temporaryDirectory
                    );

                    // Append the verified chunk to the final object.
                    try (InputStream input =
                                 Files.newInputStream(verifiedChunk)) {

                        totalBytes += input.transferTo(objectOutput);
                    }

                    // The individual chunk is no longer needed.
                    Files.deleteIfExists(verifiedChunk);
                }
            }

            // Calculate the checksum of the completely reconstructed object.
            String actualChecksum =
                    HexFormat.of().formatHex(objectDigest.digest());

            // Verify the reconstructed object's total size.
            if (totalBytes != object.getSizeBytes()) {
                throw new ObjectIntegrityException(
                        objectId,
                        "Reconstructed object size does not match metadata."
                );
            }

            // Verify the reconstructed object's SHA-256 checksum.
            boolean checksumMatches = MessageDigest.isEqual(
                    object.getChecksumSha256().getBytes(
                            StandardCharsets.US_ASCII
                    ),
                    actualChecksum.getBytes(
                            StandardCharsets.US_ASCII
                    )
            );

            if (!checksumMatches) {
                throw new ObjectIntegrityException(
                        objectId,
                        "Reconstructed object checksum does not match metadata."
                );
            }

            // Return a Resource that deletes temporary files when consumed.
            Resource resource = new DeleteOnCloseResource(
                    assembledFile,
                    temporaryDirectory
            );

            resourceCreated = true;

            return resource;

        } catch (IOException | RuntimeException exception) {

            // If reconstruction failed, immediately remove temporary files.
            try {
                deleteTemporaryDirectory(temporaryDirectory);
            } catch (IOException cleanupException) {
                exception.addSuppressed(cleanupException);
            }

            throw exception;
        }
    }

    private Path downloadVerifiedChunk(
            UUID objectId,
            ObjectChunk chunk,
            Path temporaryDirectory
    ) throws IOException {

        int chunkNumber = chunk.getId().getChunkNumber();

        // Only replicas confirmed as AVAILABLE can be used for downloading.
        List<ObjectChunkReplica> replicas =
                replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                                objectId,
                                chunkNumber
                        )
                        .stream()
                        .filter(replica ->
                                replica.getStatus() == ChunkReplicaStatus.AVAILABLE
                        )
                        .sorted(
                                Comparator.comparing(
                                        replica -> replica.getId().getNodeId()
                                )
                        )
                        .toList();

        if (replicas.isEmpty()) {
            throw new ObjectUnavailableException(
                    objectId,
                    "No available replicas for chunk " + chunkNumber
            );
        }

        List<String> failedNodes = new ArrayList<>();

        boolean integrityFailure = false;

        Path temporaryChunk = temporaryDirectory.resolve(
                "chunk-" + chunkNumber + ".tmp"
        );

        for (ObjectChunkReplica replica : replicas) {

            String nodeId = replica.getId().getNodeId();

            try {

                // Find the node's configured HTTP address.
                StorageNodeProperties.Node node =
                        nodeProperties.nodes()
                                .stream()
                                .filter(candidate ->
                                        candidate.id().equals(nodeId)
                                )
                                .findFirst()
                                .orElseThrow(() ->
                                        new IllegalStateException(
                                                "Unknown storage node: " + nodeId
                                        )
                                );

                MessageDigest chunkDigest = createSha256Digest();

                long downloadedBytes;

                // Download this replica into a temporary chunk file.
                try (
                        OutputStream fileOutput =
                                Files.newOutputStream(temporaryChunk);

                        DigestOutputStream digestOutput =
                                new DigestOutputStream(
                                        fileOutput,
                                        chunkDigest
                                )
                ) {

                    storageNodeClient.copyChunkTo(
                            node,
                            objectId,
                            chunkNumber,
                            digestOutput
                    );
                }

                downloadedBytes = Files.size(temporaryChunk);

                String actualChecksum =
                        HexFormat.of().formatHex(chunkDigest.digest());

                // Confirm that the downloaded replica is intact.
                boolean sizeMatches =
                        downloadedBytes == chunk.getSizeBytes();

                boolean checksumMatches = MessageDigest.isEqual(
                        chunk.getChecksumSha256().getBytes(
                                StandardCharsets.US_ASCII
                        ),
                        actualChecksum.getBytes(
                                StandardCharsets.US_ASCII
                        )
                );

                if (!sizeMatches || !checksumMatches) {

                    integrityFailure = true;
                    failedNodes.add(nodeId);

                    Files.deleteIfExists(temporaryChunk);

                    continue;
                }

                // Return the verified temporary chunk.
                return temporaryChunk;

            } catch (IOException | RuntimeException exception) {

                // This replica could not be retrieved.
                failedNodes.add(nodeId);

                Files.deleteIfExists(temporaryChunk);
            }
        }

        if (integrityFailure) {
            throw new ObjectIntegrityException(
                    objectId,
                    "No valid copy could be verified for chunk "
                            + chunkNumber
                            + ". Attempted nodes: "
                            + failedNodes
            );
        }

        throw new ObjectUnavailableException(
                objectId,
                "Could not retrieve chunk "
                        + chunkNumber
                        + " from nodes: "
                        + failedNodes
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

        // Delete files before their parent directory.
        List<Path> paths;

        try (var stream = Files.walk(directory)) {
            paths = stream.sorted(Comparator.reverseOrder()).toList();
        }

        for (Path path : paths) {
            Files.deleteIfExists(path);
        }
    }
}
