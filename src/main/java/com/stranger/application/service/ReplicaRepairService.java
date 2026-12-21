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
                    "storix-repair-"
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
