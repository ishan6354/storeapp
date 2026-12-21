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


/**
 * Verifies the physical integrity of distributed chunk replicas.
 *
 * PostgreSQL stores the expected size and SHA-256 checksum
 * of every logical chunk.
 *
 * However, database metadata alone cannot guarantee that
 * a physical replica still contains the correct data.
 *
 * This service downloads each selected replica as a stream
 * and compares its actual contents against the expected metadata.
 *
 * VERIFICATION RESULTS
 *
 * VERIFIED:
 * The physical chunk exists and its size and checksum match.
 *
 * MISSING:
 * The storage node confirms that the physical chunk does not exist.
 *
 * CORRUPT:
 * The physical chunk exists, but its size or checksum is incorrect.
 *
 * SKIPPED_UNHEALTHY:
 * The storage node is currently unavailable.
 *
 * SKIPPED_ALREADY_CLAIMED:
 * Another worker already owns the verification operation.
 *
 * STALE_RESULT:
 * The verification result could not be safely committed because
 * the current worker no longer owns the verification lease.
 *
 * CONCURRENCY SAFETY
 *
 * A verification lease prevents multiple workers from verifying
 * and changing the state of the same replica simultaneously.
 *
 * A heartbeat periodically extends the lease while verification
 * is running.
 *
 * The lease token is checked before recording the result.
 *
 * MEMORY EFFICIENCY
 *
 * Chunk data is streamed directly into a checksum calculator.
 * The service does not load the complete chunk into memory.
 *
 * A CountingOutputStream separately tracks the number of bytes
 * received from the storage node.
 */

@Service
@RequiredArgsConstructor
public class ReplicaVerificationService {

    private final StorageNodeProperties nodeProperties;

    private final StorageNodeHealthMonitor healthMonitor;

    private final StorageNodeClient storageNodeClient;

    private final DistributedChunkMetadataService metadataService;

    private final VerificationLeaseHeartbeatService heartbeatService;



    /**
     * Verifies one physical replica stored on a storage node.
     *
     * The method performs these operations:
     *
     * 1. Finds the configured storage node.
     * 2. Checks whether the node is healthy.
     * 3. Acquires a unique verification lease.
     * 4. Starts a heartbeat to renew the lease.
     * 5. Streams the physical chunk from the storage node.
     * 6. Calculates its actual size and SHA-256 checksum.
     * 7. Compares the actual values with the expected metadata.
     * 8. Records VERIFIED, MISSING or CORRUPT in PostgreSQL.
     * 9. Releases the verification lease.
     *
     * All metadata updates are protected by the verification lease token.
     *
     * @param objectId identifier of the original object
     * @param chunkNumber number of the logical chunk
     * @param nodeId identifier of the storage node containing the replica
     * @param expectedSizeBytes expected chunk size from PostgreSQL
     * @param expectedChecksumSha256 expected SHA-256 checksum from PostgreSQL
     * @return the result of the verification operation
     * @throws IOException if communication with the storage node fails
     */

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


    /**
     * Creates a SHA-256 message digest calculator.
     *
     * The digest processes the bytes streamed from a storage node.
     * It produces a checksum that can be compared with the checksum
     * stored in PostgreSQL.
     *
     * SHA-256 is required by the Java platform.
     *
     * @return an initialized SHA-256 MessageDigest
     * @throws IllegalStateException if SHA-256 is unavailable
     */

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



    /**
     * An output stream that counts the number of bytes written.
     *
     * Verification needs two pieces of information:
     *
     * 1. The actual contents, for calculating SHA-256.
     * 2. The actual number of bytes received, for size verification.
     *
     * This class tracks the byte count without storing the chunk.
     *
     * The bytes are forwarded to the wrapped output stream,
     * which in this service is OutputStream.nullOutputStream().
     */

    @Getter
    private static class CountingOutputStream extends FilterOutputStream {

        private long count;

        /**
         * Creates a byte-counting output stream.
         *
         * @param outputStream destination to which received bytes are forwarded
         */

        public CountingOutputStream(OutputStream outputStream) {
            super(outputStream);
        }

        @Override
        public void write(int value) throws IOException {
            out.write(value);
            count++;
        }
        /**
         * Writes a portion of a byte array and updates the byte count.
         *
         * The count increases by the number of bytes actually requested
         * for writing.
         *
         * @param bytes source byte array
         * @param offset starting position in the array
         * @param length number of bytes to write
         * @throws IOException if the wrapped output stream fails
         */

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
