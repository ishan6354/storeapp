package com.stranger.application.service;


import com.stranger.application.api.dto.response.StoredChunkResponse;
import com.stranger.application.config.StorageNodeProperties;

import com.stranger.application.domain.ChunkReplicaStatus;
import com.stranger.application.domain.ObjectChunkReplica;

import com.stranger.application.exception.ObjectIntegrityException;
import com.stranger.application.exception.ObjectUnavailableException;

import com.stranger.application.metrics.StoreAppMetrics;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.UnderReplicatedChunkProjection;

import com.stranger.application.storage.StorageNodeClient;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;

import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import java.nio.file.Files;
import java.nio.file.Path;

import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;


/**
 * Repairs missing replicas of distributed object chunks.
 *
 * A logical chunk can have multiple physical replicas stored
 * on different storage nodes.
 *
 * When one or more replicas become unavailable, the repair
 * worker identifies chunks that have fewer healthy replicas
 * than the configured replication factor.
 *
 * This service restores those missing replicas.
 *
 * REPAIR WORKFLOW
 *
 * 1. Find the existing replica records for the chunk.
 * 2. Identify healthy replicas that can act as data sources.
 * 3. Select a healthy destination node that does not already
 *    contain an existing usable replica.
 * 4. Acquire a database repair lease.
 * 5. Start a heartbeat to keep the repair lease alive.
 * 6. Download the chunk from an existing source node.
 * 7. Verify its actual size and SHA-256 checksum.
 * 8. Upload the verified chunk to the destination node.
 * 9. Verify the destination's storage confirmation.
 * 10. Mark the destination replica AVAILABLE.
 * 11. Release the repair lease and remove temporary files.
 *
 * FAILURE HANDLING
 *
 * If a source node cannot provide valid data, the service tries
 * another healthy source replica.
 *
 * If the destination rejects a conflicting physical chunk,
 * its replica metadata is marked CORRUPT so that the cleanup
 * worker can handle it.
 *
 * Other repair failures are recorded as FAILED and can be retried.
 *
 * CONCURRENCY SAFETY
 *
 * Multiple coordinator instances may attempt to repair
 * the same logical chunk.
 *
 * PostgreSQL repair leases ensure that only the current
 * lease owner can finalize the repair.
 *
 * A background heartbeat periodically renews the lease
 * while the repair is running.
 *
 * IMPORTANT
 *
 * This service coordinates repair operations.
 * StorageNodeClient performs the actual HTTP communication,
 * while DistributedChunkMetadataService manages database state.
 */
@Service
@RequiredArgsConstructor
public class ReplicaRepairService {

    private static final Logger log =
            LoggerFactory.getLogger(ReplicaRepairService.class);

    private final ObjectChunkReplicaRepository replicaRepository;

    private final StorageNodeClient storageNodeClient;

    private final StorageNodeHealthMonitor healthMonitor;

    private final ChunkPlacementService placementService;

    private final DistributedChunkMetadataService metadataService;

    private final StorageNodeProperties nodeProperties;

    private final RepairLeaseHeartbeatService heartbeatService;

    // Records replica-repair activity for Prometheus.
    private final StoreAppMetrics storeAppMetrics;

    @Value("${storeapp.repair.lease-minutes:30}")
    private long repairLeaseMinutes;

    /**
     * Repairs one under-replicated logical chunk.
     *
     * Finds a healthy source replica, selects a destination node,
     * acquires a repair lease and copies the chunk to the destination.
     *
     * The source and destination are both checked using size
     * and SHA-256 verification.
     *
     * Returns false when no suitable destination exists or
     * another coordinator already owns the repair.
     *
     * @param chunk metadata describing the under-replicated chunk
     * @return true when a new replica was successfully repaired;
     *         false when the repair could not be started
     * @throws IOException when the chunk cannot be downloaded or stored
     */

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

        // 5. Exclude nodes that already contain a usable, active,
        // or known-corrupt physical copy.
        //
        // FAILED replicas are eligible for retry because the previous
        // storage request may have failed after successfully writing the chunk.
        // MISSING replicas are also safe destinations.
        Set<String> existingReplicaNodeIds = replicas.stream()
                .filter(replica -> {

                    ChunkReplicaStatus status = replica.getStatus();

                    return status == ChunkReplicaStatus.AVAILABLE
                            || status == ChunkReplicaStatus.PENDING
                            || status == ChunkReplicaStatus.CORRUPT;
                })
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

        // 7. Calculate the expiration of this repair operation's ownership.
        Instant leaseUntil = Instant.now().plus(
                Duration.ofMinutes(repairLeaseMinutes)
        );

        // Attempt to acquire ownership of the repair in PostgreSQL.
        Optional<UUID> leaseTokenResult =
                metadataService.claimReplicaRepair(
                        objectId,
                        chunkNumber,
                        targetNode.id(),
                        healthyNodes.keySet(),
                        nodeProperties.replicationFactor(),
                        leaseUntil
                );

        // Another coordinator may own the repair,
        // or the repair may no longer be necessary.
        if (leaseTokenResult.isEmpty()) {
            return false;
        }

        UUID leaseToken = leaseTokenResult.get();



        // A repair attempt starts only after this coordinator successfully
        // acquires ownership through the PostgreSQL repair lease.
        storeAppMetrics.recordReplicaRepairAttempt();

        // Measure only the actual leased repair operation.
        long repairStartedAtNanos = System.nanoTime();


        Path temporaryDirectory = null;

        try (
                // Start periodically renewing the repair lease.
                RepairLeaseHeartbeatService.Lease heartbeat =
                        heartbeatService.start(
                                objectId,
                                chunkNumber,
                                targetNode.id(),
                                leaseToken
                        )
        ) {

            // Create temporary space for the source chunk.
            temporaryDirectory = Files.createTempDirectory(
                    "storeapp-repair-"
            );

            Path temporaryChunk = temporaryDirectory.resolve(
                    "chunk-" + chunkNumber + ".bin"
            );

            // Download a verified copy from an existing healthy node.
            downloadVerifiedSource(
                    sourceNodes,
                    objectId,
                    chunkNumber,
                    temporaryChunk,
                    chunk.getSizeBytes(),
                    chunk.getChecksumSha256()
            );

            // Send the verified chunk to the selected destination.
            StoredChunkResponse response = storageNodeClient.storeChunk(
                    targetNode,
                    objectId,
                    chunkNumber,
                    new FileSystemResource(temporaryChunk)
            );

            // Verify the destination's storage confirmation.
            verifyDestinationResponse(
                    objectId,
                    chunkNumber,
                    response,
                    chunk.getSizeBytes(),
                    chunk.getChecksumSha256()
            );

            // Ensure that the background heartbeat hasn't lost ownership.
            heartbeat.assertOwned();

            // Mark the new replica AVAILABLE.
            // The metadata service independently verifies the token and lease.
            metadataService.markRepairReplicaAvailable(
                    objectId,
                    chunkNumber,
                    targetNode.id(),
                    leaseToken
            );

        } catch (HttpClientErrorException.Conflict exception) {

            // Record a failed repair caused by a destination conflict.
            storeAppMetrics.recordReplicaRepairFailure();

            // HTTP 409 means a different physical chunk already exists
            // on the destination node.
            // Mark the replica CORRUPT so the cleanup worker can remove it.
            try {

                boolean markedCorrupt =
                        metadataService.markRepairReplicaCorrupt(
                                objectId,
                                chunkNumber,
                                targetNode.id(),
                                leaseToken
                        );

                if (!markedCorrupt) {
                    log.warn(
                            "Could not mark conflicting replica CORRUPT. "
                                    + "Repair ownership may have expired. "
                                    + "Object={}, chunk={}, node={}",
                            objectId,
                            chunkNumber,
                            targetNode.id()
                    );
                }

            } catch (RuntimeException metadataException) {

                exception.addSuppressed(metadataException);
            }

            throw exception;

        } catch (IOException | RuntimeException exception) {

            storeAppMetrics.recordReplicaRepairFailure();

            // Ordinary network or storage failures remain retryable.
            // Only the current repair owner can mark the attempt as failed.
            try {

                metadataService.markRepairReplicaFailed(
                        objectId,
                        chunkNumber,
                        targetNode.id(),
                        leaseToken
                );

            } catch (RuntimeException metadataException) {

                exception.addSuppressed(metadataException);
            }

            throw exception;

        } finally {

            try {

                // Remove temporary repair data regardless of the outcome.
                if (temporaryDirectory != null) {

                    try {

                        deleteTemporaryDirectory(temporaryDirectory);

                    } catch (IOException cleanupException) {

                        log.warn(
                                "Unable to clean temporary repair directory: {}",
                                temporaryDirectory,
                                cleanupException
                        );
                    }
                }

            } finally {

                // Record duration for every operation that acquired a lease.
                storeAppMetrics.recordReplicaRepairDuration(
                        System.nanoTime() - repairStartedAtNanos
                );
            }
        }

        // Reaching this point means the repair and heartbeat cleanup succeeded.
        storeAppMetrics.recordReplicaRepairSuccess();

        return true;
    }


    /**
     * Downloads a valid copy of a chunk from an existing replica.
     *
     * Multiple source nodes may be available.
     *
     * The service tries them one at a time:
     *
     * 1. Download the chunk into a temporary file.
     * 2. Calculate its actual size and SHA-256 checksum.
     * 3. Compare both values with the expected chunk metadata.
     * 4. Return when a valid source is found.
     *
     * Invalid or unavailable sources are skipped.
     *
     * @param sourceNodes healthy nodes that may contain the chunk
     * @param objectId identifier of the original object
     * @param chunkNumber number of the chunk
     * @param destination temporary file where the chunk is written
     * @param expectedSize expected chunk size in bytes
     * @param expectedChecksum expected SHA-256 checksum
     * @throws IOException if no usable source can provide the chunk
     */

    private void downloadVerifiedSource(
            List<StorageNodeProperties.Node> sourceNodes,
            UUID objectId,
            int chunkNumber,
            Path destination,
            long expectedSize,
            String expectedChecksum
    ) throws IOException {

        boolean integrityFailure = false;

        List<String> failedNodes = new ArrayList<>();

        // Preserve the individual failures for debugging.
        List<Throwable> sourceFailures = new ArrayList<>();

        for (StorageNodeProperties.Node sourceNode : sourceNodes) {

            // Give every source attempt its own temporary file.
            // This prevents a failed cleanup from affecting another attempt.
            Path temporarySource = Files.createTempFile(
                    destination.getParent(),
                    "source-" + chunkNumber + "-",
                    ".tmp"
            );

            try {

                // Download the chunk into this attempt's temporary file.
                try (OutputStream output =
                             Files.newOutputStream(temporarySource)) {

                    storageNodeClient.copyChunkTo(
                            sourceNode,
                            objectId,
                            chunkNumber,
                            output
                    );
                }

                // Calculate the actual size and checksum.
                StoredChunkResponse metadata =
                        calculateMetadata(temporarySource);

                // Verify the downloaded source before using it.
                if (metadata.sizeBytes() != expectedSize
                        || !checksumMatches(
                        expectedChecksum,
                        metadata.checksumSha256()
                )) {

                    integrityFailure = true;

                    throw new IOException(
                            "Source replica failed integrity verification on node "
                                    + sourceNode.id()
                    );
                }

                // Move the verified source into the expected destination path.
                // Both files are in the same temporary directory.
                Files.move(temporarySource, destination);

                // The temporary source file has been moved successfully.
                return;

            } catch (IOException | RuntimeException exception) {

                failedNodes.add(sourceNode.id());

                // Preserve the original failure if cleanup also fails.
                deleteTemporarySource(temporarySource, exception);

                sourceFailures.add(exception);

                // Continue trying the remaining healthy source replicas.
            }
        }

        // No source replica provided valid data.
        if (integrityFailure) {

            ObjectIntegrityException exception =
                    new ObjectIntegrityException(
                            objectId,
                            "No source replica passed integrity verification "
                                    + "for chunk " + chunkNumber
                                    + ". Attempted nodes: " + failedNodes
                    );

            sourceFailures.forEach(exception::addSuppressed);

            throw exception;
        }

        ObjectUnavailableException exception =
                new ObjectUnavailableException(
                        objectId,
                        "All healthy source nodes failed to provide chunk "
                                + chunkNumber
                                + ". Attempted nodes: "
                                + failedNodes
                );

        sourceFailures.forEach(exception::addSuppressed);

        throw exception;
    }
    // Attempt to remove a failed source's temporary file.
// A cleanup failure must not interrupt source-replica failover.
    private void deleteTemporarySource(
            Path temporarySource,
            Throwable originalFailure
    ) {

        try {

            Files.deleteIfExists(temporarySource);

        } catch (IOException | RuntimeException cleanupException) {

            // Preserve the original download or integrity failure.
            originalFailure.addSuppressed(cleanupException);
        }
    }

    /**
     * Calculates the actual size and SHA-256 checksum of a file.
     *
     * The file is read using a small buffer rather than loaded
     * completely into application memory.
     *
     * This is important because distributed objects may contain
     * very large chunks.
     *
     * @param file path to the local temporary chunk file
     * @return actual size and SHA-256 checksum
     * @throws IOException if the file cannot be read
     */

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

    /**
     * Verifies the storage confirmation returned by a destination node.
     *
     * Both the stored size and SHA-256 checksum must match
     * the original chunk metadata.
     *
     * A mismatch means that the destination cannot be trusted
     * as a valid replica.
     *
     * @param objectId identifier of the original object
     * @param chunkNumber number of the chunk
     * @param response metadata returned by the destination
     * @param expectedSize expected number of bytes
     * @param expectedChecksum expected SHA-256 checksum
     */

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

    /**
     * Compares two SHA-256 checksum strings.
     *
     * Returns false when either checksum is null.
     *
     * MessageDigest.isEqual performs the byte comparison.
     *
     * @param expected checksum calculated from the trusted source
     * @param actual checksum returned by the node or calculated locally
     * @return true when both checksums match
     */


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

    /**
     * Creates a SHA-256 message digest calculator.
     *
     * The digest is used to calculate the checksum of downloaded
     * chunk data without loading the complete file into memory.
     *
     * @return initialized SHA-256 MessageDigest
     */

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
     * Deletes a temporary directory and everything inside it.
     *
     * Files are deleted before their parent directories.
     * This prevents directory deletion failures caused by
     * non-empty directories.
     *
     * @param directory temporary repair directory
     * @throws IOException if any file or directory cannot be deleted
     */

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
