package com.stranger.application.worker;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.repository.CorruptReplicaProjection;
import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.service.CorruptReplicaCleanupService;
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
class CorruptReplicaCleanupWorkerTest {

    private static final UUID OBJECT_ID = UUID.fromString(
            "8e3e1ab6-efac-46c4-8423-37f2376ad43b"
    );

    private static final int BATCH_SIZE = 50;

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
    private CorruptReplicaCleanupService cleanupService;

    @Mock
    private StorageNodeHealthMonitor healthMonitor;

    private CorruptReplicaCleanupWorker cleanupWorker;

    @BeforeEach
    void setUp() {

        // Construct the actual worker using mocked dependencies.
        cleanupWorker = new CorruptReplicaCleanupWorker(
                replicaRepository,
                cleanupService,
                healthMonitor
        );

        // Set the batch size normally injected by Spring.
        ReflectionTestUtils.setField(
                cleanupWorker,
                "batchSize",
                BATCH_SIZE
        );
    }

    // =========================================================
    // TEST 1: Skip cleanup when no storage nodes are healthy.
    // =========================================================

    @Test
    void cleanupCorruptReplicas_shouldSkipWhenNoHealthyNodesExist() {

        // Arrange: no storage nodes are currently healthy.
        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of());

        // Act.
        cleanupWorker.cleanupCorruptReplicas();

        // Assert: no repository query or physical cleanup occurs.
        verify(healthMonitor).getAvailableNodes();

        verifyNoInteractions(replicaRepository);
        verifyNoInteractions(cleanupService);
    }

    // =========================================================
    // TEST 2: Stop when no corrupted replicas are found.
    // =========================================================

    @Test
    void cleanupCorruptReplicas_shouldStopWhenNoCandidatesExist() {

        // Arrange: two storage nodes are healthy.
        givenHealthyNodes();

        // The repository finds no eligible corrupted replicas.
        when(replicaRepository.findCorruptReplicasForCleanup(
                List.of(NODE_1.id(), NODE_2.id()),
                BATCH_SIZE
        )).thenReturn(List.of());

        // Act.
        cleanupWorker.cleanupCorruptReplicas();

        // Assert: the repository was queried correctly.
        verify(replicaRepository).findCorruptReplicasForCleanup(
                List.of(NODE_1.id(), NODE_2.id()),
                BATCH_SIZE
        );

        // Nothing needs physical cleanup.
        verifyNoInteractions(cleanupService);
    }

    // =========================================================
    // TEST 3: Process multiple corrupted replicas.
    // =========================================================

    @Test
    void cleanupCorruptReplicas_shouldProcessAllCandidates()
            throws IOException {

        // Arrange: configure two healthy storage nodes.
        givenHealthyNodes();

        CorruptReplicaProjection replica1 =
                createProjection(1, NODE_1.id());

        CorruptReplicaProjection replica2 =
                createProjection(2, NODE_2.id());

        when(replicaRepository.findCorruptReplicasForCleanup(
                anyList(),
                eq(BATCH_SIZE)
        )).thenReturn(List.of(replica1, replica2));

        // Both physical cleanup operations succeed.
        when(cleanupService.cleanupCorruptReplica(replica1))
                .thenReturn(true);

        when(cleanupService.cleanupCorruptReplica(replica2))
                .thenReturn(true);

        // Act.
        cleanupWorker.cleanupCorruptReplicas();

        // Assert: both candidates were processed.
        verify(cleanupService).cleanupCorruptReplica(replica1);

        verify(cleanupService).cleanupCorruptReplica(replica2);

        verify(cleanupService, times(2))
                .cleanupCorruptReplica(any());
    }

    // =========================================================
    // TEST 4: Continue when another coordinator owns a lease.
    // =========================================================

    @Test
    void cleanupCorruptReplicas_shouldContinueWhenCleanupIsSkipped()
            throws IOException {

        // Arrange.
        givenHealthyNodes();

        CorruptReplicaProjection replica1 =
                createProjection(1, NODE_1.id());

        CorruptReplicaProjection replica2 =
                createProjection(2, NODE_2.id());

        when(replicaRepository.findCorruptReplicasForCleanup(
                anyList(),
                eq(BATCH_SIZE)
        )).thenReturn(List.of(replica1, replica2));

        // Another coordinator has already claimed replica 1.
        when(cleanupService.cleanupCorruptReplica(replica1))
                .thenReturn(false);

        // Replica 2 can still be cleaned.
        when(cleanupService.cleanupCorruptReplica(replica2))
                .thenReturn(true);

        // Act.
        assertDoesNotThrow(
                () -> cleanupWorker.cleanupCorruptReplicas()
        );

        // Assert: skipping replica 1 must not stop replica 2.
        verify(cleanupService).cleanupCorruptReplica(replica1);

        verify(cleanupService).cleanupCorruptReplica(replica2);
    }

    // =========================================================
    // TEST 5: Continue after an individual I/O failure.
    // =========================================================

    @Test
    void cleanupCorruptReplicas_shouldContinueAfterIoFailure()
            throws IOException {

        // Arrange.
        givenHealthyNodes();

        CorruptReplicaProjection replica1 =
                createProjection(1, NODE_1.id());

        CorruptReplicaProjection replica2 =
                createProjection(2, NODE_2.id());

        when(replicaRepository.findCorruptReplicasForCleanup(
                anyList(),
                eq(BATCH_SIZE)
        )).thenReturn(List.of(replica1, replica2));

        // The first storage-node request fails.
        when(cleanupService.cleanupCorruptReplica(replica1))
                .thenThrow(new IOException("Storage node unavailable."));

        // The second cleanup succeeds.
        when(cleanupService.cleanupCorruptReplica(replica2))
                .thenReturn(true);

        // Act: the worker should catch the first failure.
        assertDoesNotThrow(
                () -> cleanupWorker.cleanupCorruptReplicas()
        );

        // Assert: both replicas were attempted.
        verify(cleanupService).cleanupCorruptReplica(replica1);

        verify(cleanupService).cleanupCorruptReplica(replica2);
    }

    // =========================================================
    // TEST 6: Continue after an unexpected runtime failure.
    // =========================================================

    @Test
    void cleanupCorruptReplicas_shouldContinueAfterRuntimeFailure()
            throws IOException {

        // Arrange.
        givenHealthyNodes();

        CorruptReplicaProjection replica1 =
                createProjection(1, NODE_1.id());

        CorruptReplicaProjection replica2 =
                createProjection(2, NODE_2.id());

        when(replicaRepository.findCorruptReplicasForCleanup(
                anyList(),
                eq(BATCH_SIZE)
        )).thenReturn(List.of(replica1, replica2));

        // Simulate an unexpected runtime exception.
        when(cleanupService.cleanupCorruptReplica(replica1))
                .thenThrow(new IllegalStateException(
                        "Unexpected cleanup failure."
                ));

        // The second cleanup succeeds.
        when(cleanupService.cleanupCorruptReplica(replica2))
                .thenReturn(true);

        // Act.
        assertDoesNotThrow(
                () -> cleanupWorker.cleanupCorruptReplicas()
        );

        // Assert: the second candidate was still processed.
        verify(cleanupService).cleanupCorruptReplica(replica1);

        verify(cleanupService).cleanupCorruptReplica(replica2);
    }

    // =========================================================
    // TEST 7: Reject an invalid batch size.
    // =========================================================

    @Test
    void cleanupCorruptReplicas_shouldSkipWhenBatchSizeIsInvalid() {

        // Arrange: configure an invalid batch size.
        ReflectionTestUtils.setField(
                cleanupWorker,
                "batchSize",
                0
        );

        // Act.
        cleanupWorker.cleanupCorruptReplicas();

        // Assert: no health check or database query is performed.
        verifyNoInteractions(healthMonitor);
        verifyNoInteractions(replicaRepository);
        verifyNoInteractions(cleanupService);
    }

    // =========================================================
    // TEST HELPER METHODS.
    // =========================================================

    private void givenHealthyNodes() {

        // Make both configured nodes available.
        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of(NODE_1, NODE_2));
    }

    private CorruptReplicaProjection createProjection(
            int chunkNumber,
            String nodeId
    ) {

        // Create a mock repository projection.
        CorruptReplicaProjection replica =
                mock(CorruptReplicaProjection.class);

        // Provide the parent object identity.
        when(replica.getObjectId())
                .thenReturn(OBJECT_ID);

        // Provide the logical chunk identity.
        when(replica.getChunkNumber())
                .thenReturn(chunkNumber);

        // Provide the physical storage-node identity.
        when(replica.getNodeId())
                .thenReturn(nodeId);

        return replica;
    }
}