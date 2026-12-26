package com.stranger.application.worker;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.ReplicaVerificationProjection;
import com.stranger.application.service.ReplicaVerificationResult;
import com.stranger.application.service.ReplicaVerificationService;
import com.stranger.application.service.StorageNodeHealthMonitor;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ReplicaVerificationWorkerTest {

    private static final UUID OBJECT_ID = UUID.fromString(
            "8e3e1ab6-efac-46c4-8423-37f2376ad43b"
    );

    private static final int BATCH_SIZE = 50;

    private static final long EXPECTED_SIZE = 1024L;

    private static final String EXPECTED_CHECKSUM =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    private static final StorageNodeProperties.Node NODE_1 =
            new StorageNodeProperties.Node(
                    "storage-node-1",
                    "http://localhost:8081"
            );

    private static final StorageNodeProperties.Node NODE_2 =
            new StorageNodeProperties.Node(
                    "storage-node-2",
                    "http://localhost:8082"
            );

    @Mock
    private ObjectChunkReplicaRepository replicaRepository;

    @Mock
    private ReplicaVerificationService verificationService;

    @Mock
    private StorageNodeHealthMonitor healthMonitor;

    private ReplicaVerificationWorker verificationWorker;

    @BeforeEach
    void setUp() {

        // Construct the actual worker with mocked dependencies.
        verificationWorker = new ReplicaVerificationWorker(
                replicaRepository,
                verificationService,
                healthMonitor
        );

        // Set the batch size normally injected by Spring.
        ReflectionTestUtils.setField(
                verificationWorker,
                "batchSize",
                BATCH_SIZE
        );
    }

    // =========================================================
    // TEST 1: Skip verification when no nodes are healthy.
    // =========================================================

    @Test
    void verifyReplicas_shouldSkipWhenNoHealthyNodesExist() {

        // Arrange: no storage nodes are currently healthy.
        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of());

        // Act.
        verificationWorker.verifyReplicas();

        // Assert: no repository query or verification is performed.
        verifyNoInteractions(replicaRepository, verificationService);
    }

    // =========================================================
    // TEST 2: No replicas require verification.
    // =========================================================

    @Test
    void verifyReplicas_shouldStopWhenNoCandidatesExist() {

        // Arrange: two storage nodes are healthy.
        givenHealthyNodes();

        // The repository returns an empty candidate list.
        when(replicaRepository.findNextReplicasForVerification(
                List.of(NODE_1.id(), NODE_2.id()),
                BATCH_SIZE
        )).thenReturn(List.of());

        // Act.
        verificationWorker.verifyReplicas();

        // Assert: the repository query was executed.
        verify(replicaRepository).findNextReplicasForVerification(
                List.of(NODE_1.id(), NODE_2.id()),
                BATCH_SIZE
        );

        // No replica requires verification.
        verifyNoInteractions(verificationService);
    }

    // =========================================================
    // TEST 3: Verify a candidate using its expected metadata.
    // =========================================================

    @Test
    void verifyReplicas_shouldVerifyCandidateUsingExpectedMetadata()
            throws IOException {

        // Arrange: create a replica projection.
        givenHealthyNodes();

        ReplicaVerificationProjection replica =
                createProjection(1, "storage-node-1");

        when(replicaRepository.findNextReplicasForVerification(
                anyList(),
                eq(BATCH_SIZE)
        )).thenReturn(List.of(replica));

        // Simulate successful integrity verification.
        when(verificationService.verifyReplica(
                OBJECT_ID,
                1,
                NODE_1.id(),
                EXPECTED_SIZE,
                EXPECTED_CHECKSUM
        )).thenReturn(ReplicaVerificationResult.VERIFIED);

        // Act.
        verificationWorker.verifyReplicas();

        // Assert: the actual verification service receives
        // the correct object, chunk, node, size and checksum.
        verify(verificationService).verifyReplica(
                OBJECT_ID,
                1,
                NODE_1.id(),
                EXPECTED_SIZE,
                EXPECTED_CHECKSUM
        );
    }

    // =========================================================
    // TEST 4: Handle every verification result.
    // =========================================================

    @Test
    void verifyReplicas_shouldHandleAllVerificationResults()
            throws IOException {

        // Arrange: all replicas belong to healthy nodes.
        givenHealthyNodes();

        ReplicaVerificationProjection replica1 =
                createProjection(1, NODE_1.id());

        ReplicaVerificationProjection replica2 =
                createProjection(2, NODE_1.id());

        ReplicaVerificationProjection replica3 =
                createProjection(3, NODE_1.id());

        ReplicaVerificationProjection replica4 =
                createProjection(4, NODE_2.id());

        ReplicaVerificationProjection replica5 =
                createProjection(5, NODE_2.id());

        ReplicaVerificationProjection replica6 =
                createProjection(6, NODE_2.id());

        when(replicaRepository.findNextReplicasForVerification(
                anyList(),
                eq(BATCH_SIZE)
        )).thenReturn(List.of(
                replica1,
                replica2,
                replica3,
                replica4,
                replica5,
                replica6
        ));

        // Configure each possible verification outcome.
        when(verificationService.verifyReplica(
                OBJECT_ID, 1, NODE_1.id(),
                EXPECTED_SIZE, EXPECTED_CHECKSUM
        )).thenReturn(ReplicaVerificationResult.VERIFIED);

        when(verificationService.verifyReplica(
                OBJECT_ID, 2, NODE_1.id(),
                EXPECTED_SIZE, EXPECTED_CHECKSUM
        )).thenReturn(ReplicaVerificationResult.MISSING);

        when(verificationService.verifyReplica(
                OBJECT_ID, 3, NODE_1.id(),
                EXPECTED_SIZE, EXPECTED_CHECKSUM
        )).thenReturn(ReplicaVerificationResult.CORRUPT);

        when(verificationService.verifyReplica(
                OBJECT_ID, 4, NODE_2.id(),
                EXPECTED_SIZE, EXPECTED_CHECKSUM
        )).thenReturn(ReplicaVerificationResult.STALE_RESULT);

        when(verificationService.verifyReplica(
                OBJECT_ID, 5, NODE_2.id(),
                EXPECTED_SIZE, EXPECTED_CHECKSUM
        )).thenReturn(ReplicaVerificationResult.SKIPPED_UNHEALTHY);

        when(verificationService.verifyReplica(
                OBJECT_ID, 6, NODE_2.id(),
                EXPECTED_SIZE, EXPECTED_CHECKSUM
        )).thenReturn(ReplicaVerificationResult.SKIPPED_ALREADY_CLAIMED);

        // Act: process all six candidates.
        assertDoesNotThrow(
                () -> verificationWorker.verifyReplicas()
        );

        // Assert: every candidate was processed.
        verify(verificationService, times(6)).verifyReplica(
                any(),
                anyInt(),
                anyString(),
                anyLong(),
                anyString()
        );
    }

    // =========================================================
    // TEST 5: Continue after an individual replica I/O failure.
    // =========================================================

    @Test
    void verifyReplicas_shouldContinueAfterIoFailure()
            throws IOException {

        // Arrange: create two candidates.
        givenHealthyNodes();

        ReplicaVerificationProjection replica1 =
                createProjection(1, NODE_1.id());

        ReplicaVerificationProjection replica2 =
                createProjection(2, NODE_2.id());

        when(replicaRepository.findNextReplicasForVerification(
                anyList(),
                eq(BATCH_SIZE)
        )).thenReturn(List.of(replica1, replica2));

        // The first replica produces an I/O failure.
        when(verificationService.verifyReplica(
                OBJECT_ID,
                1,
                NODE_1.id(),
                EXPECTED_SIZE,
                EXPECTED_CHECKSUM
        )).thenThrow(new IOException("Temporary storage-node failure."));

        // The second replica verifies successfully.
        when(verificationService.verifyReplica(
                OBJECT_ID,
                2,
                NODE_2.id(),
                EXPECTED_SIZE,
                EXPECTED_CHECKSUM
        )).thenReturn(ReplicaVerificationResult.VERIFIED);

        // Act: the worker should handle the first error internally.
        assertDoesNotThrow(
                () -> verificationWorker.verifyReplicas()
        );

        // Assert: both replicas were attempted.
        verify(verificationService).verifyReplica(
                OBJECT_ID,
                1,
                NODE_1.id(),
                EXPECTED_SIZE,
                EXPECTED_CHECKSUM
        );

        verify(verificationService).verifyReplica(
                OBJECT_ID,
                2,
                NODE_2.id(),
                EXPECTED_SIZE,
                EXPECTED_CHECKSUM
        );
    }

    // =========================================================
    // TEST 6: Continue after an unexpected runtime failure.
    // =========================================================

    @Test
    void verifyReplicas_shouldContinueAfterRuntimeFailure() throws IOException {

        // Arrange: create two candidates.
        givenHealthyNodes();

        ReplicaVerificationProjection replica1 =
                createProjection(1, NODE_1.id());

        ReplicaVerificationProjection replica2 =
                createProjection(2, NODE_2.id());

        when(replicaRepository.findNextReplicasForVerification(
                anyList(),
                eq(BATCH_SIZE)
        )).thenReturn(List.of(replica1, replica2));

        // The first verification produces an unexpected runtime exception.
        when(verificationService.verifyReplica(
                OBJECT_ID,
                1,
                NODE_1.id(),
                EXPECTED_SIZE,
                EXPECTED_CHECKSUM
        )).thenThrow(new IllegalStateException("Unexpected verification failure."));

        // The second replica verifies successfully.
        when(verificationService.verifyReplica(
                OBJECT_ID,
                2,
                NODE_2.id(),
                EXPECTED_SIZE,
                EXPECTED_CHECKSUM
        )).thenReturn(ReplicaVerificationResult.VERIFIED);

        // Act.
        assertDoesNotThrow(
                () -> verificationWorker.verifyReplicas()
        );

        // Assert: failure of the first replica didn't stop the second.
        verify(verificationService, times(1)).verifyReplica(
                OBJECT_ID,
                1,
                NODE_1.id(),
                EXPECTED_SIZE,
                EXPECTED_CHECKSUM
        );

        verify(verificationService, times(1)).verifyReplica(
                OBJECT_ID,
                2,
                NODE_2.id(),
                EXPECTED_SIZE,
                EXPECTED_CHECKSUM
        );
    }

    // =========================================================
    // TEST HELPER METHODS.
    // =========================================================

    private void givenHealthyNodes() {

        // Configure two healthy storage nodes.
        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of(NODE_1, NODE_2));
    }

    private ReplicaVerificationProjection createProjection(
            int chunkNumber,
            String nodeId
    ) {

        // Create a mock projection returned by the repository query.
        ReplicaVerificationProjection replica =
                mock(ReplicaVerificationProjection.class);

        // Provide the logical object and chunk identity.
        when(replica.getObjectId())
                .thenReturn(OBJECT_ID);

        when(replica.getChunkNumber())
                .thenReturn(chunkNumber);

        // Provide the physical storage-node identity.
        when(replica.getNodeId())
                .thenReturn(nodeId);

        // Provide the expected metadata used for integrity verification.
        when(replica.getExpectedSizeBytes())
                .thenReturn(EXPECTED_SIZE);

        when(replica.getExpectedChecksumSha256())
                .thenReturn(EXPECTED_CHECKSUM);

        return replica;
    }
}