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
import com.stranger.application.storage.TemporaryDirectoryLease;
import com.stranger.application.storage.StorageNodeClient;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;


/**
 * Downloads and reconstructs objects stored across multiple storage nodes.
 *
 * DISTRIBUTED STORAGE
 *
 * StoreApp divides an original file into smaller logical chunks.
 * Each chunk can have multiple physical replicas stored on
 * different storage nodes.
 *
 * This service retrieves one valid replica of every chunk and
 * reconstructs the original file in its correct order.
 *
 * MAIN RESPONSIBILITIES
 *
 * 1. Retrieve logical chunk metadata from PostgreSQL.
 * 2. Create a temporary directory for reconstruction.
 * 3. Retrieve each chunk from an available storage node.
 * 4. Verify the size and SHA-256 checksum of every downloaded chunk.
 * 5. Assemble chunks in their original order.
 * 6. Verify the reconstructed object's total size.
 * 7. Verify the reconstructed object's SHA-256 checksum.
 * 8. Return a Resource that cleans up temporary files when consumed.
 *
 * REPLICA FAILOVER
 *
 * A chunk may have multiple AVAILABLE replicas.
 *
 * If one storage node cannot provide a valid copy,
 * this service tries another available replica.
 *
 * DATA INTEGRITY
 *
 * Every individual chunk is checked against its expected
 * size and checksum stored in PostgreSQL.
 *
 * The reconstructed object is then checked again against
 * the original object's metadata.
 *
 * MEMORY EFFICIENCY
 *
 * Chunk data is streamed directly into temporary files.
 * The service does not load an entire large object into memory.
 *
 * TEMPORARY FILE LIFECYCLE
 *
 * If reconstruction fails, temporary files are deleted immediately.
 *
 * If reconstruction succeeds, DeleteOnCloseResource deletes
 * the temporary directory when the HTTP response finishes
 * reading and closes its input stream.
 */
@Service
@RequiredArgsConstructor
public class DistributedObjectDownloadService {

    private final ObjectChunkRepository chunkRepository;
    private final ObjectChunkReplicaRepository replicaRepository;

    private final StorageNodeClient storageNodeClient;
    private final StorageNodeProperties nodeProperties;
    private final StorageNodeHealthMonitor healthMonitor;
    /**
     * Reconstructs and downloads a complete distributed object.
     *
     * First, retrieves all logical chunks in ascending chunk-number order.
     *
     * Then, for every chunk:
     *
     * 1. Checks that its chunk number is correct.
     * 2. Retrieves a valid physical replica.
     * 3. Verifies the individual chunk's integrity.
     * 4. Appends the verified chunk to the assembled file.
     *
     * After all chunks have been assembled, verifies the complete
     * object's size and SHA-256 checksum.
     *
     * On success, returns a DeleteOnCloseResource that removes
     * temporary files when the consumer closes the download stream.
     *
     * On failure, immediately attempts to delete temporary files.
     *
     * @param object active distributed object to download
     * @return reconstructed file as a Spring Resource
     * @throws IOException if file access or storage-node communication fails
     * @throws ObjectUnavailableException if no usable chunk replica exists
     * @throws ObjectIntegrityException if chunk ordering, size or checksum
     *         verification fails
     */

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

        // Read the current health snapshot once for this download.
        // Reusing it avoids unnecessary Redis lookups for every chunk.
        Set<String> healthyNodeIds = healthMonitor.getAvailableNodes()
                .stream()
                .map(StorageNodeProperties.Node::id)
                .collect(Collectors.toUnmodifiableSet());

        // Create a temporary directory for the assembled object.
        Path temporaryDirectory =
                Files.createTempDirectory("storapp-download-");

        Path assembledFile =
                temporaryDirectory.resolve("object.bin");

        TemporaryDirectoryLease directoryLease = null;

        try {

            directoryLease =
                    TemporaryDirectoryLease.acquire(temporaryDirectory);

            MessageDigest objectDigest = createSha256Digest();

            long totalBytes = 0;

            try (
                    DigestOutputStream objectOutput =
                            new DigestOutputStream(
                                    Files.newOutputStream(assembledFile),
                                    objectDigest
                            )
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
                            temporaryDirectory,
                            healthyNodeIds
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
            Resource resource = new DeleteOnCloseResource(assembledFile, temporaryDirectory, directoryLease);

            return resource;

        } catch (IOException | RuntimeException exception) {

            // If reconstruction failed, immediately remove temporary files.
            try {
                deleteTemporaryDirectory(temporaryDirectory);
            } catch (IOException cleanupException) {
                exception.addSuppressed(cleanupException);
            }

            if (directoryLease != null) {

                try {
                    directoryLease.close();

                } catch (IOException leaseCleanupException) {
                    exception.addSuppressed(leaseCleanupException);
                }
            }

            throw exception;
        }
    }

    /**
     * Retrieves one verified physical replica of a logical chunk.
     *
     * The method retrieves replicas whose database status is AVAILABLE.
     *
     * It tries the candidates sequentially:
     *
     * 1. Finds the configured storage-node address.
     * 2. Downloads the physical chunk into a temporary file.
     * 3. Calculates its actual size and SHA-256 checksum.
     * 4. Compares both values with the logical chunk metadata.
     *
     * If a replica cannot be retrieved or fails integrity verification,
     * that candidate is skipped and the next replica is attempted.
     *
     * A valid temporary chunk is returned immediately.
     *
     * If no replica can provide valid data:
     *
     * - ObjectIntegrityException is thrown when downloaded copies
     *   were found to contain invalid data.
     * - ObjectUnavailableException is thrown when no usable copy
     *   could be retrieved.
     *
     * @param objectId identifier of the original object
     * @param chunk logical chunk metadata
     * @param temporaryDirectory directory used for downloaded files
     * @return path to the verified temporary chunk
     * @throws IOException if no usable replica can be retrieved
     */


    private Path downloadVerifiedChunk(
            UUID objectId,
            ObjectChunk chunk,
            Path temporaryDirectory,
            Set<String> healthyNodeIds
    ) throws IOException {

        int chunkNumber = chunk.getId().getChunkNumber();

        // Retrieve replicas that are currently marked AVAILABLE.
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
                                Comparator
                                        // Healthy nodes receive priority.
                                        // false sorts before true.
                                        .comparing((ObjectChunkReplica replica) ->
                                                !healthyNodeIds.contains(
                                                        replica.getId().getNodeId()
                                                )
                                        )

                                        // Preserve deterministic ordering among nodes
                                        // having the same health classification.
                                        .thenComparing(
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

        // Preserve individual failures for debugging.
        List<Throwable> replicaFailures = new ArrayList<>();

        boolean integrityFailure = false;

        // Try each available replica until a valid copy is found.
        for (ObjectChunkReplica replica : replicas) {

            String nodeId = replica.getId().getNodeId();

            // Each replica gets its own temporary file.
            Path temporaryChunk = null;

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

                // Create a unique temporary file for this replica attempt.
                temporaryChunk = Files.createTempFile(
                        temporaryDirectory,
                        "chunk-" + chunkNumber + "-",
                        ".tmp"
                );

                MessageDigest chunkDigest = createSha256Digest();

                // Download the replica while calculating its checksum.
                try (
                        DigestOutputStream digestOutput =
                                new DigestOutputStream(
                                        Files.newOutputStream(temporaryChunk),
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

                // Calculate the actual downloaded size and checksum.
                long downloadedBytes = Files.size(temporaryChunk);

                String actualChecksum =
                        HexFormat.of().formatHex(chunkDigest.digest());

                // Compare the downloaded data with PostgreSQL metadata.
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

                    // Record why this particular replica was rejected.
                    IOException failure = new IOException(
                            "Replica integrity verification failed on node "
                                    + nodeId
                                    + " for chunk "
                                    + chunkNumber
                    );

                    // Attempt cleanup without interrupting replica failover.
                    deleteTemporaryChunk(temporaryChunk, failure);

                    replicaFailures.add(failure);

                    continue;
                }

                // This replica passed both size and checksum verification.
                return temporaryChunk;

            } catch (IOException | RuntimeException exception) {

                // This replica could not be retrieved or processed.
                failedNodes.add(nodeId);

                // Preserve the original failure if cleanup also fails.
                if (temporaryChunk != null) {
                    deleteTemporaryChunk(temporaryChunk, exception);
                }

                replicaFailures.add(exception);

                // Continue trying the remaining available replicas.
            }
        }

        // No replica provided valid data.
        if (integrityFailure) {

            ObjectIntegrityException exception =
                    new ObjectIntegrityException(
                            objectId,
                            "No valid copy could be verified for chunk "
                                    + chunkNumber
                                    + ". Attempted nodes: "
                                    + failedNodes
                    );

            // Preserve the individual replica failures for diagnostics.
            replicaFailures.forEach(exception::addSuppressed);

            throw exception;
        }

        ObjectUnavailableException exception =
                new ObjectUnavailableException(
                        objectId,
                        "Could not retrieve chunk "
                                + chunkNumber
                                + " from nodes: "
                                + failedNodes
                );

        replicaFailures.forEach(exception::addSuppressed);

        throw exception;
    }

    // Attempts to delete a failed replica's temporary file.
// A cleanup failure must not replace the original replica failure.
    private void deleteTemporaryChunk(
            Path temporaryChunk,
            Throwable originalFailure
    ) {

        try {

            Files.deleteIfExists(temporaryChunk);

        } catch (IOException cleanupException) {

            // Preserve the original failure and attach cleanup information.
            originalFailure.addSuppressed(cleanupException);
        }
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


    /**
     * Removes a temporary directory and all files contained within it.
     *
     * Files are deleted before their parent directories.
     *
     * This method is used when reconstruction fails and its temporary
     * files must be removed immediately.
     *
     * @param directory temporary directory to remove
     * @throws IOException if a file or directory cannot be deleted
     */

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
