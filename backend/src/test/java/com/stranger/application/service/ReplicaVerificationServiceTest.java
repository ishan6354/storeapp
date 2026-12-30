package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.exception.ChunkMissingOnNodeException;
import com.stranger.application.repository.ReplicaVerificationProjection;
import com.stranger.application.storage.StorageNodeClient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.io.OutputStream;

import java.nio.charset.StandardCharsets;

import java.security.MessageDigest;

import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ReplicaVerificationServiceTest {

    private static final UUID OBJECT_ID = UUID.fromString(
            "8e3e1ab6-efac-46c4-8423-37f2376ad43b"
    );

    private static final int CHUNK_NUMBER = 1;

    private static final String NODE_ID = "storage-node-1";

    private static final UUID LEASE_TOKEN = UUID.randomUUID();

    // Expected contents of the stored chunk.
    private static final byte[] CHUNK_DATA =
            "StoreApp replica verification test data"
                    .getBytes(StandardCharsets.UTF_8);

    // Expected checksum of the original chunk.
    private static final String EXPECTED_CHECKSUM =
            calculateChecksum(CHUNK_DATA);

    // Configure the storage node used by these tests.
    private static final StorageNodeProperties.Node NODE =
            new StorageNodeProperties.Node(
                    NODE_ID,
                    "http://localhost:8081"
            );

    @Mock
    private StorageNodeHealthMonitor healthMonitor;

    @Mock
    private StorageNodeClient storageNodeClient;

    @Mock
    private DistributedChunkMetadataService metadataService;

    private StorageNodeProperties nodeProperties;

    private VerificationLeaseHeartbeatService heartbeatService;

    private ReplicaVerificationService verificationService;

    @BeforeEach
    void setUp() {

        // Configure the StoreApp storage cluster.
        nodeProperties = new StorageNodeProperties(
                List.of(
                        NODE,
                        new StorageNodeProperties.Node(
                                "storage-node-2",
                                "http://localhost:8082"
                        ),
                        new StorageNodeProperties.Node(
                                "storage-node-3",
                                "http://localhost:8083"
                        )
                ),
                2
        );

        // Construct the real heartbeat service.
        // Its default renewal interval is longer than these tests.
        heartbeatService = new VerificationLeaseHeartbeatService(
                metadataService
        );

        // Set a positive heartbeat interval because this service
// is manually constructed rather than created by Spring.
        ReflectionTestUtils.setField(
                heartbeatService,
                "renewalIntervalSeconds",
                60L
        );

        // Construct the actual verification service.
        verificationService = new ReplicaVerificationService(
                nodeProperties,
                healthMonitor,
                storageNodeClient,
                metadataService,
                heartbeatService
        );
    }

    @AfterEach
    void shutDownHeartbeatService() {

        // Stop heartbeat scheduler threads after every test.
        heartbeatService.shutdown();
    }

    // =========================================================
    // TEST 1: Correct data passes integrity verification.
    // =========================================================

    @Test
    void verifyReplica_shouldReturnVerifiedWhenChecksumMatches()
            throws Exception {

        // Arrange: make the target storage node healthy.
        givenHealthyNode();

        // Arrange: successfully acquire a verification lease.
        givenVerificationLease();

        // Make the storage node return the original chunk bytes.
        givenSourceData(CHUNK_DATA);

        // The metadata service confirms successful verification.
        when(metadataService.markReplicaVerified(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        )).thenReturn(true);

        // Act: verify the physical replica.
        ReplicaVerificationResult result =
                verificationService.verifyReplica(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        NODE_ID,
                        CHUNK_DATA.length,
                        EXPECTED_CHECKSUM
                );

        // Assert: the replica is verified successfully.
        assertEquals(
                ReplicaVerificationResult.VERIFIED,
                result
        );

        // Verify that the node was streamed exactly once.
        verify(storageNodeClient).copyChunkTo(
                eq(NODE),
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );

        // Verify that PostgreSQL records successful verification.
        verify(metadataService).markReplicaVerified(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // The verification lease must eventually be released.
        verify(metadataService).releaseReplicaVerification(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );
    }

    // =========================================================
    // TEST 2: An unhealthy storage node is skipped.
    // =========================================================

    @Test
    void verifyReplica_shouldSkipUnhealthyNode() throws Exception {

        // Arrange: the target node is unavailable.
        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of());

        // Act: attempt verification.
        ReplicaVerificationResult result =
                verificationService.verifyReplica(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        NODE_ID,
                        CHUNK_DATA.length,
                        EXPECTED_CHECKSUM
                );

        // Assert: verification is skipped.
        assertEquals(
                ReplicaVerificationResult.SKIPPED_UNHEALTHY,
                result
        );

        // No lease should be acquired.
        verifyNoInteractions(metadataService);

        // No storage-node request should occur.
        verifyNoInteractions(storageNodeClient);
    }

    // =========================================================
    // TEST 3: Another coordinator already owns verification.
    // =========================================================

    @Test
    void verifyReplica_shouldSkipWhenAnotherCoordinatorOwnsLease()
            throws Exception {

        // Arrange: target node is healthy.
        givenHealthyNode();

        // Another coordinator already owns the verification lease.
        when(metadataService.beginReplicaVerification(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        )).thenReturn(Optional.empty());

        // Act: attempt verification.
        ReplicaVerificationResult result =
                verificationService.verifyReplica(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        NODE_ID,
                        CHUNK_DATA.length,
                        EXPECTED_CHECKSUM
                );

        // Assert: the existing owner is respected.
        assertEquals(
                ReplicaVerificationResult.SKIPPED_ALREADY_CLAIMED,
                result
        );

        // No physical verification should occur.
        verifyNoInteractions(storageNodeClient);

        // No lease release should occur because we acquired no lease.
        verify(metadataService, never())
                .releaseReplicaVerification(
                        any(),
                        anyInt(),
                        any(),
                        any()
                );
    }

    // =========================================================
    // TEST 4: A missing physical chunk is detected.
    // =========================================================

    @Test
    void verifyReplica_shouldMarkReplicaMissingWhenNodeReturns404()
            throws Exception {

        // Arrange: target node is healthy and lease is acquired.
        givenHealthyNode();
        givenVerificationLease();

        // Simulate an HTTP 404 response from the storage node.
        doThrow(new ChunkMissingOnNodeException(
                NODE_ID,
                OBJECT_ID,
                CHUNK_NUMBER
        )).when(storageNodeClient).copyChunkTo(
                eq(NODE),
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );

        // The metadata service accepts the MISSING transition.
        when(metadataService.markReplicaMissing(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        )).thenReturn(true);

        // Act: verify the replica.
        ReplicaVerificationResult result =
                verificationService.verifyReplica(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        NODE_ID,
                        CHUNK_DATA.length,
                        EXPECTED_CHECKSUM
                );

        // Assert: the missing copy is detected.
        assertEquals(
                ReplicaVerificationResult.MISSING,
                result
        );

        // The missing state must be recorded in PostgreSQL.
        verify(metadataService).markReplicaMissing(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // The verification lease must be released.
        verify(metadataService).releaseReplicaVerification(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );
    }

    // =========================================================
    // TEST 5: Incorrect checksum means the replica is CORRUPT.
    // =========================================================

    @Test
    void verifyReplica_shouldMarkReplicaCorruptWhenChecksumDiffers()
            throws Exception {

        // Arrange: target node is healthy and lease is acquired.
        givenHealthyNode();
        givenVerificationLease();

        // Return data that differs from the original chunk.
        byte[] corruptedData =
                "Modified chunk contents".getBytes(StandardCharsets.UTF_8);

        givenSourceData(corruptedData);

        // The metadata service accepts the CORRUPT transition.
        when(metadataService.markReplicaCorrupt(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        )).thenReturn(true);

        // Act: verify the physical replica.
        ReplicaVerificationResult result =
                verificationService.verifyReplica(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        NODE_ID,
                        CHUNK_DATA.length,
                        EXPECTED_CHECKSUM
                );

        // Assert: incorrect contents are detected.
        assertEquals(
                ReplicaVerificationResult.CORRUPT,
                result
        );

        // The corrupt state must be recorded in PostgreSQL.
        verify(metadataService).markReplicaCorrupt(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // A corrupt replica must not be marked VERIFIED.
        verify(metadataService, never())
                .markReplicaVerified(
                        any(),
                        anyInt(),
                        any(),
                        any()
                );

        // Release the verification lease.
        verify(metadataService).releaseReplicaVerification(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );
    }

    // =========================================================
    // TEST 6: Incorrect size also means the replica is CORRUPT.
    // =========================================================

    @Test
    void verifyReplica_shouldDetectIncorrectChunkSize()
            throws Exception {

        // Arrange: target node is healthy and lease is acquired.
        givenHealthyNode();
        givenVerificationLease();

        // Return the original contents plus one extra byte.
        byte[] incorrectSizeData = new byte[CHUNK_DATA.length + 1];

        System.arraycopy(
                CHUNK_DATA,
                0,
                incorrectSizeData,
                0,
                CHUNK_DATA.length
        );

        incorrectSizeData[CHUNK_DATA.length] = 1;

        givenSourceData(incorrectSizeData);

        when(metadataService.markReplicaCorrupt(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        )).thenReturn(true);

        // Act: verify using the original expected size.
        ReplicaVerificationResult result =
                verificationService.verifyReplica(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        NODE_ID,
                        CHUNK_DATA.length,
                        EXPECTED_CHECKSUM
                );

        // Assert: incorrect size is detected.
        assertEquals(
                ReplicaVerificationResult.CORRUPT,
                result
        );

        verify(metadataService).markReplicaCorrupt(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );
    }

    // =========================================================
    // TEST 7: A stale verification result is rejected.
    // =========================================================

    @Test
    void verifyReplica_shouldReturnStaleResultWhenMetadataRejectsOwnership()
            throws Exception {

        // Arrange: node is healthy and the verification lease is acquired.
        givenHealthyNode();
        givenVerificationLease();

        givenSourceData(CHUNK_DATA);

        // Simulate another process changing the replica state
        // before this verification result can be recorded.
        when(metadataService.markReplicaVerified(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        )).thenReturn(false);

        // Act: verification completes but ownership is no longer valid.
        ReplicaVerificationResult result =
                verificationService.verifyReplica(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        NODE_ID,
                        CHUNK_DATA.length,
                        EXPECTED_CHECKSUM
                );

        // Assert: the stale result is not accepted.
        assertEquals(
                ReplicaVerificationResult.STALE_RESULT,
                result
        );

        // The verification lease release is still attempted.
        verify(metadataService).releaseReplicaVerification(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );
    }

    // =========================================================
    // TEST 8: I/O failures release the lease.
    // =========================================================

    @Test
    void verifyReplica_shouldReleaseLeaseWhenStorageRequestFails()
            throws Exception {

        // Arrange: target node is healthy and lease is acquired.
        givenHealthyNode();
        givenVerificationLease();

        // Simulate a temporary storage-node failure.
        doThrow(new IOException("Storage node temporarily unavailable"))
                .when(storageNodeClient).copyChunkTo(
                        eq(NODE),
                        eq(OBJECT_ID),
                        eq(CHUNK_NUMBER),
                        any(OutputStream.class)
                );

        // Act and assert: the original I/O failure propagates.
        assertThrows(
                IOException.class,
                () -> verificationService.verifyReplica(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        NODE_ID,
                        CHUNK_DATA.length,
                        EXPECTED_CHECKSUM
                )
        );

        // No successful verification should be recorded.
        verify(metadataService, never())
                .markReplicaVerified(
                        any(),
                        anyInt(),
                        any(),
                        any()
                );

        // The finally block must release the lease.
        verify(metadataService).releaseReplicaVerification(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );
    }

    // =========================================================
    // TEST 9: Unknown storage nodes are rejected.
    // =========================================================

    @Test
    void verifyReplica_shouldRejectUnknownStorageNode() {

        // Act and assert: an unknown node is not in configuration.
        assertThrows(
                IllegalArgumentException.class,
                () -> verificationService.verifyReplica(
                        OBJECT_ID,
                        CHUNK_NUMBER,
                        "unknown-node",
                        CHUNK_DATA.length,
                        EXPECTED_CHECKSUM
                )
        );

        // No health check or network request should occur.
        verifyNoInteractions(healthMonitor);
        verifyNoInteractions(storageNodeClient);
        verifyNoInteractions(metadataService);
    }

    // =========================================================
    // TEST HELPER METHODS.
    // =========================================================

    // =========================================================
    // CLEANUP-SPECIFIC VERIFICATION TESTS
    // =========================================================

    @Test
    void verifyReplicaForCorruptCleanup_shouldRetainLeaseAfterSuccessfulVerification()
            throws Exception {

        givenHealthyNode();
        givenVerificationLease();
        givenSourceData(CHUNK_DATA);

        ReplicaVerificationProjection candidate = givenCandidate();

        when(metadataService.markReplicaVerifiedForCorruptCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        )).thenReturn(true);

        Optional<ReplicaVerificationService.VerifiedReplicaLease> result =
                verificationService.verifyReplicaForCorruptCleanup(candidate);

        assertTrue(result.isPresent());

        ReplicaVerificationService.VerifiedReplicaLease lease =
                result.orElseThrow();

        lease.assertOwned();

        // Successful verification must not release the lease immediately.
        verify(metadataService).markReplicaVerifiedForCorruptCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        verify(metadataService, never()).releaseReplicaVerification(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // Closing the handle releases the protected alternate replica.
        lease.close();

        assertThrows(
                IllegalStateException.class,
                lease::assertOwned
        );

        verify(metadataService).releaseReplicaVerification(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );
    }

    @Test
    void verifyReplicaForCorruptCleanup_shouldMarkIncorrectChecksumCorrupt()
            throws Exception {

        givenHealthyNode();
        givenVerificationLease();

        byte[] corruptedData =
                "Modified chunk contents".getBytes(StandardCharsets.UTF_8);

        givenSourceData(corruptedData);

        ReplicaVerificationProjection candidate = givenCandidate();

        when(metadataService.markReplicaCorrupt(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        )).thenReturn(true);

        Optional<ReplicaVerificationService.VerifiedReplicaLease> result =
                verificationService.verifyReplicaForCorruptCleanup(candidate);

        assertTrue(result.isEmpty());

        verify(metadataService).markReplicaCorrupt(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        verify(metadataService, never())
                .markReplicaVerifiedForCorruptCleanup(
                        any(),
                        anyInt(),
                        any(),
                        any()
                );

        verify(metadataService).releaseReplicaVerification(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );
    }

    @Test
    void verifyReplicaForCorruptCleanup_shouldRejectIncorrectSize()
            throws Exception {

        givenHealthyNode();
        givenVerificationLease();

        byte[] incorrectSizeData = new byte[CHUNK_DATA.length + 1];

        System.arraycopy(
                CHUNK_DATA,
                0,
                incorrectSizeData,
                0,
                CHUNK_DATA.length
        );

        incorrectSizeData[CHUNK_DATA.length] = 1;

        givenSourceData(incorrectSizeData);

        ReplicaVerificationProjection candidate = givenCandidate();

        when(metadataService.markReplicaCorrupt(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        )).thenReturn(true);

        Optional<ReplicaVerificationService.VerifiedReplicaLease> result =
                verificationService.verifyReplicaForCorruptCleanup(candidate);

        assertTrue(result.isEmpty());

        verify(metadataService).markReplicaCorrupt(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        verify(metadataService).releaseReplicaVerification(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );
    }

    @Test
    void verifyReplicaForCorruptCleanup_shouldMarkMissingWhenPhysicalChunkIsMissing()
            throws Exception {

        givenHealthyNode();
        givenVerificationLease();

        ReplicaVerificationProjection candidate = givenCandidate();

        doThrow(new ChunkMissingOnNodeException(
                NODE_ID,
                OBJECT_ID,
                CHUNK_NUMBER
        )).when(storageNodeClient).copyChunkTo(
                eq(NODE),
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );

        when(metadataService.markReplicaMissing(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        )).thenReturn(true);

        Optional<ReplicaVerificationService.VerifiedReplicaLease> result =
                verificationService.verifyReplicaForCorruptCleanup(candidate);

        assertTrue(result.isEmpty());

        verify(metadataService).markReplicaMissing(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        verify(metadataService).releaseReplicaVerification(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );
    }

    @Test
    void verifyReplicaForCorruptCleanup_shouldReleaseLeaseWhenStorageRequestFails()
            throws Exception {

        givenHealthyNode();
        givenVerificationLease();

        ReplicaVerificationProjection candidate = givenCandidate();

        doThrow(new IOException("Storage node temporarily unavailable"))
                .when(storageNodeClient).copyChunkTo(
                        eq(NODE),
                        eq(OBJECT_ID),
                        eq(CHUNK_NUMBER),
                        any(OutputStream.class)
                );

        assertThrows(
                IOException.class,
                () -> verificationService.verifyReplicaForCorruptCleanup(candidate)
        );

        verify(metadataService, never())
                .markReplicaVerifiedForCorruptCleanup(
                        any(),
                        anyInt(),
                        any(),
                        any()
                );

        verify(metadataService).releaseReplicaVerification(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );
    }

    @Test
    void verifyReplicaForCorruptCleanup_shouldSkipWhenLeaseCannotBeClaimed()
            throws Exception {

        givenHealthyNode();

        ReplicaVerificationProjection candidate = givenCandidate();

        when(metadataService.beginReplicaVerification(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        )).thenReturn(Optional.empty());

        Optional<ReplicaVerificationService.VerifiedReplicaLease> result =
                verificationService.verifyReplicaForCorruptCleanup(candidate);

        assertTrue(result.isEmpty());

        verifyNoInteractions(storageNodeClient);

        verify(metadataService, never()).releaseReplicaVerification(
                any(),
                anyInt(),
                any(),
                any()
        );
    }

    @Test
    void verifyReplicaForCorruptCleanup_shouldReleaseLeaseWhenMetadataRejectsVerification()
            throws Exception {

        givenHealthyNode();
        givenVerificationLease();
        givenSourceData(CHUNK_DATA);

        ReplicaVerificationProjection candidate = givenCandidate();

        when(metadataService.markReplicaVerifiedForCorruptCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        )).thenReturn(false);

        Optional<ReplicaVerificationService.VerifiedReplicaLease> result =
                verificationService.verifyReplicaForCorruptCleanup(candidate);

        assertTrue(result.isEmpty());

        verify(metadataService).releaseReplicaVerification(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );
    }

    @Test
    void verifyReplicaForCorruptCleanup_shouldSkipUnhealthyAlternate()
            throws Exception {

        when(healthMonitor.getAvailableNodes()).thenReturn(List.of());

        ReplicaVerificationProjection candidate = givenCandidate();

        Optional<ReplicaVerificationService.VerifiedReplicaLease> result =
                verificationService.verifyReplicaForCorruptCleanup(candidate);

        assertTrue(result.isEmpty());

        verifyNoInteractions(metadataService);
        verifyNoInteractions(storageNodeClient);
    }


    private ReplicaVerificationProjection givenCandidate() {

        ReplicaVerificationProjection candidate =
                mock(ReplicaVerificationProjection.class);

        when(candidate.getObjectId()).thenReturn(OBJECT_ID);
        when(candidate.getChunkNumber()).thenReturn(CHUNK_NUMBER);
        when(candidate.getNodeId()).thenReturn(NODE_ID);

        when(candidate.getExpectedSizeBytes())
                .thenReturn((long) CHUNK_DATA.length);

        when(candidate.getExpectedChecksumSha256())
                .thenReturn(EXPECTED_CHECKSUM);

        return candidate;
    }

    private void givenHealthyNode() {

        // Make the configured target node healthy.
        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of(NODE));
    }

    private void givenVerificationLease() {

        // Simulate successful verification lease acquisition.
        when(metadataService.beginReplicaVerification(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID
        )).thenReturn(Optional.of(LEASE_TOKEN));
    }

    private void givenSourceData(byte[] data) throws Exception {

        // Simulate streaming the physical chunk into the supplied output.
        doAnswer(invocation -> {

            OutputStream destination = invocation.getArgument(3);

            destination.write(data);

            return null;

        }).when(storageNodeClient).copyChunkTo(
                eq(NODE),
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                any(OutputStream.class)
        );
    }

    private static String calculateChecksum(byte[] data) {

        // Calculate the expected SHA-256 checksum.
        try {

            MessageDigest digest = MessageDigest.getInstance("SHA-256");

            return HexFormat.of().formatHex(
                    digest.digest(data)
            );

        } catch (Exception exception) {

            throw new IllegalStateException(
                    "Unable to calculate test checksum.",
                    exception
            );
        }
    }
}