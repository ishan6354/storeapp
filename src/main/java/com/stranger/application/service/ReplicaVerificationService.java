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

    private final VerificationLeaseHeartbeatService heartbeatService;


    public ReplicaVerificationResult verifyReplica(
            UUID objectId,
            int chunkNumber,
            String nodeId,
            long expectedSizeBytes,
            String expectedChecksumSha256
    ) throws IOException {

        // Find the storage node configuration.
        StorageNodeProperties.Node node = nodeProperties.nodes()
                .stream()
                .filter(candidate -> candidate.id().equals(nodeId))
                .findFirst()
                .orElseThrow(() ->
                        new IllegalArgumentException(
                                "Unknown storage node: " + nodeId
                        )
                );

        // Do not verify replicas on currently unhealthy nodes.
        boolean nodeHealthy = healthMonitor.getAvailableNodes()
                .stream()
                .anyMatch(availableNode ->
                        availableNode.id().equals(nodeId)
                );

        if (!nodeHealthy) {
            return ReplicaVerificationResult.SKIPPED_UNHEALTHY;
        }

        // Claim the replica and obtain a unique verification token.
        Optional<UUID> verificationLease =
                metadataService.beginReplicaVerification(
                        objectId,
                        chunkNumber,
                        nodeId
                );

        if (verificationLease.isEmpty()) {
            return ReplicaVerificationResult.SKIPPED_ALREADY_CLAIMED;
        }

        UUID leaseToken = verificationLease.get();

        try {

            // Start periodically renewing the verification lease.
            try (VerificationLeaseHeartbeatService.Lease lease =
                         heartbeatService.start(
                                 objectId,
                                 chunkNumber,
                                 nodeId,
                                 leaseToken
                         )) {

                // Create a SHA-256 digest for the downloaded chunk.
                MessageDigest digest = createSha256Digest();

                // Count downloaded bytes without storing the chunk.
                CountingOutputStream counter = new CountingOutputStream(
                        OutputStream.nullOutputStream()
                );

                try (DigestOutputStream output =
                             new DigestOutputStream(counter, digest)) {

                    // Stream the chunk directly from the storage node.
                    storageNodeClient.copyChunkTo(
                            node,
                            objectId,
                            chunkNumber,
                            output
                    );

                } catch (ChunkMissingOnNodeException exception) {

                    // Ensure we still own the verification lease.
                    lease.assertOwned();

                    // Record that the storage node confirmed the chunk is missing.
                    boolean updated = metadataService.markReplicaMissing(
                            objectId,
                            chunkNumber,
                            nodeId,
                            leaseToken
                    );

                    return updated
                            ? ReplicaVerificationResult.MISSING
                            : ReplicaVerificationResult.STALE_RESULT;
                }

                // Calculate the downloaded chunk's checksum.
                String actualChecksum = HexFormat.of()
                        .formatHex(digest.digest());

                long actualSize = counter.getCount();

                // Compare the downloaded content against PostgreSQL metadata.
                boolean sizeMatches = actualSize == expectedSizeBytes;

                boolean checksumMatches = actualChecksum.equalsIgnoreCase(
                        expectedChecksumSha256
                );

                if (!sizeMatches || !checksumMatches) {

                    // Ensure we still own the verification lease.
                    lease.assertOwned();

                    // Record the corrupted replica.
                    boolean updated = metadataService.markReplicaCorrupt(
                            objectId,
                            chunkNumber,
                            nodeId,
                            leaseToken
                    );

                    return updated
                            ? ReplicaVerificationResult.CORRUPT
                            : ReplicaVerificationResult.STALE_RESULT;
                }

                // Ensure we still own the verification lease.
                lease.assertOwned();

                // Record successful verification.
                boolean updated = metadataService.markReplicaVerified(
                        objectId,
                        chunkNumber,
                        nodeId,
                        leaseToken
                );

                return updated
                        ? ReplicaVerificationResult.VERIFIED
                        : ReplicaVerificationResult.STALE_RESULT;
            }

        } finally {

            // Release the lease after verification finishes or fails.
            // Token validation prevents releasing another coordinator's lease.
            metadataService.releaseReplicaVerification(
                    objectId,
                    chunkNumber,
                    nodeId,
                    leaseToken
            );
        }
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
