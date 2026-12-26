package com.stranger.application.service;

import com.stranger.application.repository.ObjectChunkReplicaRepository;
import com.stranger.application.repository.OverReplicatedChunkProjection;
import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.domain.ObjectChunkReplica;
import com.stranger.application.storage.StorageNodeClient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ExcessReplicaCleanupServiceTest {

    private static final UUID OBJECT_ID =
            UUID.fromString("8e3e1ab6-efac-46c4-8423-37f2376ad43b");

    private static final int CHUNK_NUMBER = 1;

    private static final int REPLICATION_FACTOR = 2;

    private static final UUID LEASE_TOKEN = UUID.randomUUID();

    // Configure three storage nodes for the test cluster.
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

    private static final StorageNodeProperties.Node NODE_3 =
            new StorageNodeProperties.Node(
                    "storage-node-3",
                    "http://localhost:8083"
            );

    @Mock
    private StorageNodeHealthMonitor healthMonitor;

    @Mock
    private StorageNodeClient storageNodeClient;

    @Mock
    private DistributedChunkMetadataService metadataService;

    @Mock
    private ObjectChunkReplicaRepository replicaRepository;

    @Mock
    private ChunkPlacementService placementService;

    private ExcessReplicaCleanupService cleanupService;

    @BeforeEach
    void setUp() {

        // Create the same cluster configuration used by the service.
        StorageNodeProperties nodeProperties =
                new StorageNodeProperties(
                        List.of(NODE_1, NODE_2, NODE_3),
                        REPLICATION_FACTOR
                );

        // Construct the service with mocked external dependencies.
        cleanupService = new ExcessReplicaCleanupService(
                nodeProperties,
                healthMonitor,
                storageNodeClient,
                metadataService,
                replicaRepository,
                placementService
        );

        // Set the cleanup lease duration normally supplied by Spring.
        ReflectionTestUtils.setField(
                cleanupService,
                "cleanupLeaseMinutes",
                10L
        );
    }

    @Test
    void cleanupExcessReplica_shouldDeleteNonPreferredReplica()
            throws Exception {

        // Arrange: configure a chunk with three healthy AVAILABLE replicas.
        givenThreeHealthyReplicas();

        // Arrange: allow the metadata service to grant the cleanup lease.
        givenCleanupLease();

        // Act: execute excess-replica cleanup.
        boolean cleaned = cleanupService.cleanupExcessReplica(
                createChunkProjection()
        );

        // Assert: cleanup completed successfully.
        assertTrue(cleaned);

        // Node 3 is non-preferred, so its physical chunk must be deleted.
        verify(storageNodeClient).deleteChunk(
                NODE_3,
                OBJECT_ID,
                CHUNK_NUMBER
        );

        // Metadata must be updated after physical deletion.
        InOrder order = inOrder(storageNodeClient, metadataService);

        order.verify(storageNodeClient).deleteChunk(
                NODE_3,
                OBJECT_ID,
                CHUNK_NUMBER
        );

        order.verify(metadataService).markExcessReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3.id(),
                LEASE_TOKEN
        );

        // The cleanup lease must eventually be released.
        order.verify(metadataService).releaseExcessReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3.id(),
                LEASE_TOKEN
        );
    }

    @Test
    void cleanupExcessReplica_shouldRejectWhenPreferredNodeIsUnhealthy() throws IOException {

        // Arrange: Node 1 is unavailable, even though it is preferred.
        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of(NODE_2, NODE_3));

        when(placementService.selectPreferredNodesForChunk(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(List.of(NODE_1, NODE_2));

        // Act: attempt cleanup.
        boolean cleaned = cleanupService.cleanupExcessReplica(
                createChunkProjection()
        );

        // Assert: cleanup is rejected to protect the preferred placement.
        assertFalse(cleaned);

        verifyNoInteractions(replicaRepository);
        verifyNoInteractions(metadataService);
        verifyNoInteractions(storageNodeClient);
    }

    @Test
    void cleanupExcessReplica_shouldRejectWhenPreferredReplicaIsMissing() throws IOException {

        // Arrange: all nodes are healthy, but Node 2 has no AVAILABLE copy.
        givenHealthyCluster();

        when(placementService.selectPreferredNodesForChunk(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(List.of(NODE_1, NODE_2));

        when(replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(List.of(
                availableReplica(NODE_1.id()),
                availableReplica(NODE_3.id())
        ));

        // Act: attempt cleanup.
        boolean cleaned = cleanupService.cleanupExcessReplica(
                createChunkProjection()
        );

        // Assert: the service must preserve the remaining copies.
        assertFalse(cleaned);

        verifyNoInteractions(metadataService);
        verifyNoInteractions(storageNodeClient);
    }

    @Test
    void cleanupExcessReplica_shouldDoNothingWhenReplicationFactorIsSatisfied() throws IOException {

        // Arrange: the chunk has exactly two AVAILABLE replicas.
        givenHealthyCluster();

        when(placementService.selectPreferredNodesForChunk(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(List.of(NODE_1, NODE_2));

        when(replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(List.of(
                availableReplica(NODE_1.id()),
                availableReplica(NODE_2.id())
        ));

        // Act: attempt cleanup.
        boolean cleaned = cleanupService.cleanupExcessReplica(
                createChunkProjection()
        );

        // Assert: no excess replica exists.
        assertFalse(cleaned);

        verifyNoInteractions(metadataService);
        verifyNoInteractions(storageNodeClient);
    }

    @Test
    void cleanupExcessReplica_shouldStopWhenCleanupLeaseCannotBeClaimed() throws IOException {

        // Arrange: the chunk has three healthy AVAILABLE replicas.
        givenThreeHealthyReplicas();

        // Simulate another coordinator already owning the cleanup operation.
        when(metadataService.claimExcessReplicaCleanup(
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                eq(NODE_3.id()),
                anySet(),
                anySet(),
                eq(REPLICATION_FACTOR),
                any()
        )).thenReturn(Optional.empty());

        // Act: attempt cleanup.
        boolean cleaned = cleanupService.cleanupExcessReplica(
                createChunkProjection()
        );

        // Assert: no physical deletion is allowed without a lease.
        assertFalse(cleaned);

        verify(storageNodeClient, never())
                .deleteChunk(any(), any(), anyInt());

        verify(metadataService, never())
                .markExcessReplicaCleaned(
                        any(),
                        anyInt(),
                        any(),
                        any()
                );

        verify(metadataService, never())
                .releaseExcessReplicaCleanup(
                        any(),
                        anyInt(),
                        any(),
                        any()
                );
    }

    @Test
    void cleanupExcessReplica_shouldNotUpdateMetadataWhenPhysicalDeletionFails() {

        // Arrange: a cleanup lease is successfully acquired.
        givenThreeHealthyReplicas();
        givenCleanupLease();

        // Simulate an HTTP failure while contacting the storage node.
        doThrow(new RestClientException("Storage node deletion failed"))
                .when(storageNodeClient)
                .deleteChunk(
                        NODE_3,
                        OBJECT_ID,
                        CHUNK_NUMBER
                );

        // Act and assert: the physical deletion exception propagates.
        assertThrows(
                RestClientException.class,
                () -> cleanupService.cleanupExcessReplica(
                        createChunkProjection()
                )
        );

        // The database must not claim that physical deletion succeeded.
        verify(metadataService, never())
                .markExcessReplicaCleaned(
                        any(),
                        anyInt(),
                        any(),
                        any()
                );

        // The lease must still be released in the finally block.
        verify(metadataService).releaseExcessReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_3.id(),
                LEASE_TOKEN
        );
    }

    // ---------------------------------------------------------
    // Test helper methods
    // ---------------------------------------------------------

    private void givenHealthyCluster() {

        // Make all three storage nodes available.
        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of(NODE_1, NODE_2, NODE_3));
    }

    private void givenThreeHealthyReplicas() {

        // Configure all nodes as healthy.
        givenHealthyCluster();

        // Nodes 1 and 2 are the preferred placement nodes.
        when(placementService.selectPreferredNodesForChunk(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(List.of(NODE_1, NODE_2));

        // All three nodes currently hold an AVAILABLE replica.
        when(replicaRepository.findAllById_ObjectIdAndId_ChunkNumber(
                OBJECT_ID,
                CHUNK_NUMBER
        )).thenReturn(List.of(
                availableReplica(NODE_1.id()),
                availableReplica(NODE_2.id()),
                availableReplica(NODE_3.id())
        ));
    }

    private void givenCleanupLease() {

        // Simulate successful acquisition of the cleanup lease.
        when(metadataService.claimExcessReplicaCleanup(
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                eq(NODE_3.id()),
                anySet(),
                anySet(),
                eq(REPLICATION_FACTOR),
                any()
        )).thenReturn(Optional.of(LEASE_TOKEN));
    }

    private ObjectChunkReplica availableReplica(String nodeId) {

        // Create a replica record and mark the physical copy AVAILABLE.
        ObjectChunkReplica replica = new ObjectChunkReplica(
                OBJECT_ID,
                CHUNK_NUMBER,
                nodeId
        );

        replica.markAvailable();

        return replica;
    }

    private OverReplicatedChunkProjection createChunkProjection() {

        // Mock the projection returned by the repository query.
        OverReplicatedChunkProjection projection =
                mock(OverReplicatedChunkProjection.class);

        when(projection.getObjectId()).thenReturn(OBJECT_ID);

        when(projection.getChunkNumber()).thenReturn(CHUNK_NUMBER);

        return projection;
    }
}