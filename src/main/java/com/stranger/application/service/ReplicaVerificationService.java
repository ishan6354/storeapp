package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.exception.ChunkMissingOnNodeException;

import com.stranger.application.storage.StorageNodeClient;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;

import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ReplicaVerificationService {

    private final StorageNodeProperties nodeProperties;

    private final StorageNodeHealthMonitor healthMonitor;

    private final StorageNodeClient storageNodeClient;

    private final DistributedChunkMetadataService metadataService;


    public ReplicaVerificationResult verifyReplica(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            long expectedSizeBytes,
            String expectedChecksumSha256
    ) throws IOException {

        // Find the storage node configuration using its ID.
        StorageNodeProperties.Node node = nodeProperties.nodes()
                .stream()
                .filter(candidate -> candidate.id().equals(nodeId))
                .findFirst()
                .orElseThrow(() ->
                        new IllegalArgumentException(
                                "Unknown storage node: " + nodeId
                        )
                );

        // Do not attempt verification if the node is currently unhealthy.
        boolean nodeHealthy = healthMonitor.getAvailableNodes()
                .stream()
                .anyMatch(availableNode -> availableNode.id().equals(nodeId));

        if (!nodeHealthy) {
            return ReplicaVerificationResult.SKIPPED_UNHEALTHY;
        }

        // Claim this replica for verification and obtain its fresh timestamp.
        Optional<Instant> verificationTimestamp =
                metadataService.beginReplicaVerification(
                        objectId,
                        chunkNumber,
                        nodeId
                );

// Another coordinator may have already claimed this replica.
        if (verificationTimestamp.isEmpty()) {
            return ReplicaVerificationResult.SKIPPED_ALREADY_CLAIMED;
        }

// Use this timestamp to reject outdated verification results.
        Instant expectedUpdatedAt = verificationTimestamp.get();

        // Create a SHA-256 digest for verifying the downloaded chunk.
        MessageDigest digest = createSha256Digest();

        // Count the bytes received without storing them on disk.
        CountingOutputStream counter = new CountingOutputStream(
                OutputStream.nullOutputStream()
        );

        try (DigestOutputStream output =
                     new DigestOutputStream(counter, digest)) {

            // Stream the chunk from the storage node into the digest.
            storageNodeClient.copyChunkTo(
                    node,
                    objectId,
                    chunkNumber,
                    output
            );

        } catch (ChunkMissingOnNodeException exception) {

            // The node explicitly confirmed that this chunk is missing.
            boolean updated = metadataService.markReplicaMissing(
                    objectId,
                    chunkNumber,
                    nodeId,
                    expectedUpdatedAt
            );

            return updated
                    ? ReplicaVerificationResult.MISSING
                    : ReplicaVerificationResult.STALE_RESULT;
        }

        // Calculate the checksum of the received chunk.
        String actualChecksum = HexFormat.of()
                .formatHex(digest.digest());

        long actualSize = counter.getCount();

        // Both size and checksum must match the PostgreSQL metadata.
        boolean sizeMatches = actualSize == expectedSizeBytes;

        boolean checksumMatches = actualChecksum.equalsIgnoreCase(
                expectedChecksumSha256
        );

        if (!sizeMatches || !checksumMatches) {

            // Record corruption only if the replica hasn't changed
            // since this verification operation started.
            boolean updated = metadataService.markReplicaCorrupt(
                    objectId,
                    chunkNumber,
                    nodeId,
                    expectedUpdatedAt
            );

            return updated
                    ? ReplicaVerificationResult.CORRUPT
                    : ReplicaVerificationResult.STALE_RESULT;
        }
        // The downloaded chunk passed both integrity checks.
// Update its verification timestamp so the worker can rotate batches.
        boolean updated = metadataService.markReplicaVerified(
                objectId,
                chunkNumber,
                nodeId,
                expectedUpdatedAt
        );

        return updated
                ? ReplicaVerificationResult.VERIFIED
                : ReplicaVerificationResult.STALE_RESULT;
    }


    private MessageDigest createSha256Digest() {

        try {
            return MessageDigest.getInstance("SHA-256");

        } catch (NoSuchAlgorithmException exception) {

            // SHA-256 is required by the Java platform.
            throw new IllegalStateException(
                    "SHA-256 algorithm is not available.",
                    exception
            );
        }
    }


    // Counts bytes passing through the output stream.
    @Getter
    private static class CountingOutputStream extends FilterOutputStream {

        private long count;

        public CountingOutputStream(OutputStream outputStream) {
            super(outputStream);
        }

        @Override
        public void write(int value) throws IOException {
            out.write(value);
            count++;
        }

        @Override
        public void write(
                byte[] bytes,
                int offset,
                int length
        ) throws IOException {

            out.write(bytes, offset, length);
            count += length;
        }

    }
}
