package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.repository.CorruptReplicaProjection;
import com.stranger.application.storage.StorageNodeClient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClientException;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CorruptReplicaCleanupServiceTest {

    private static final UUID OBJECT_ID =
            UUID.fromString("8e3e1ab6-efac-46c4-8423-37f2376ad43b");

    private static final int CHUNK_NUMBER = 1;

    private static final String NODE_ID = "storage-node-3";

    private static final UUID LEASE_TOKEN = UUID.randomUUID();

    private static final StorageNodeProperties.Node NODE =
            new StorageNodeProperties.Node(
                    NODE_ID,
                    "http://localhost:8083"
            );

    @Mock
    private StorageNodeHealthMonitor healthMonitor;

    @Mock
    private StorageNodeClient storageNodeClient;

    @Mock
    private DistributedChunkMetadataService metadataService;

    @Mock
    private CorruptReplicaProjection replicaProjection;

    private CorruptReplicaCleanupService cleanupService;

    @BeforeEach
    void setUp() {

        // Configure the three-node StoreApp cluster.
        StorageNodeProperties nodeProperties =
                new StorageNodeProperties(
                        List.of(
                                new StorageNodeProperties.Node(
                                        "storage-node-1",
                                        "http://localhost:8081"
                                ),
                                new StorageNodeProperties.Node(
                                        "storage-node-2",
                                        "http://localhost:8082"
                                ),
                                NODE
                        ),
                        2
                );

        // Construct the actual cleanup service using mocked dependencies.
        cleanupService = new CorruptReplicaCleanupService(
                nodeProperties,
                healthMonitor,
                storageNodeClient,
                metadataService
        );

        // Set the cleanup lease duration normally injected by Spring.
        ReflectionTestUtils.setField(
                cleanupService,
                "cleanupLeaseMinutes",
                10L
        );

        // Configure the replica projection returned by the repository.
        when(replicaProjection.getObjectId())
                .thenReturn(OBJECT_ID);

        when(replicaProjection.getChunkNumber())
                .thenReturn(CHUNK_NUMBER);

        when(replicaProjection.getNodeId())
                .thenReturn(NODE_ID);
    }

    @Test
    void cleanupCorruptReplica_shouldDeletePhysicalChunkAndUpdateMetadata()
            throws Exception {

        // Arrange: make the target storage node healthy.
        givenHealthyNode();

        // Arrange: allow the metadata service to grant the cleanup lease.
        givenCleanupLease();

        // Simulate successful metadata transition after physical deletion.
        when(metadataService.markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        )).thenReturn(true);

        // Act: execute corrupt replica cleanup.
        boolean cleaned = cleanupService.cleanupCorruptReplica(
                replicaProjection
        );

        // Assert: cleanup completed successfully.
        assertTrue(cleaned);

        // Verify physical deletion happens before the metadata transition.
        InOrder order = inOrder(storageNodeClient, metadataService);

        order.verify(storageNodeClient).deleteChunk(
                NODE,
                OBJECT_ID,
                CHUNK_NUMBER
        );

        order.verify(metadataService).markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );

        // Verify that the cleanup lease is released.
        order.verify(metadataService).releaseCorruptReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );
    }

    @Test
    void cleanupCorruptReplica_shouldRejectUnhealthyNode() throws Exception {

        // Arrange: the target node is not healthy.
        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of());

        // Act: attempt corrupt replica cleanup.
        boolean cleaned = cleanupService.cleanupCorruptReplica(
                replicaProjection
        );

        // Assert: cleanup is rejected.
        assertFalse(cleaned);

        // No physical deletion or metadata operation should occur.
        verifyNoInteractions(metadataService);
        verifyNoInteractions(storageNodeClient);
    }

    @Test
    void cleanupCorruptReplica_shouldStopWhenLeaseCannotBeClaimed()
            throws Exception {

        // Arrange: the node is healthy.
        givenHealthyNode();

        // Another coordinator already owns the cleanup operation.
        when(metadataService.claimCorruptReplicaCleanup(
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                eq(NODE_ID),
                any(Instant.class)
        )).thenReturn(Optional.empty());

        // Act: attempt cleanup.
        boolean cleaned = cleanupService.cleanupCorruptReplica(
                replicaProjection
        );

        // Assert: cleanup must not proceed without a lease.
        assertFalse(cleaned);

        verify(storageNodeClient, never())
                .deleteChunk(any(), any(), anyInt());

        verify(metadataService, never())
                .markCorruptReplicaCleaned(
                        any(),
                        anyInt(),
                        any(),
                        any()
                );

        verify(metadataService, never())
                .releaseCorruptReplicaCleanup(
                        any(),
                        anyInt(),
                        any(),
                        any()
                );
    }

    @Test
    void cleanupCorruptReplica_shouldPreserveMetadataWhenPhysicalDeletionFails()
            throws Exception {

        // Arrange: node is healthy and cleanup lease is acquired.
        givenHealthyNode();
        givenCleanupLease();

        // Simulate an HTTP failure from the storage node.
        doThrow(new RestClientException("Storage node deletion failed"))
                .when(storageNodeClient)
                .deleteChunk(
                        NODE,
                        OBJECT_ID,
                        CHUNK_NUMBER
                );

        // Act and assert: the storage exception propagates.
        assertThrows(
                RestClientException.class,
                () -> cleanupService.cleanupCorruptReplica(
                        replicaProjection
                )
        );

        // Metadata must not be updated after physical deletion fails.
        verify(metadataService, never())
                .markCorruptReplicaCleaned(
                        any(),
                        anyInt(),
                        any(),
                        any()
                );

        // The finally block must still release the cleanup lease.
        verify(metadataService).releaseCorruptReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );
    }

    @Test
    void cleanupCorruptReplica_shouldReturnFalseWhenMetadataTransitionFails()
            throws Exception {

        // Arrange: node is healthy and cleanup lease is acquired.
        givenHealthyNode();
        givenCleanupLease();

        // Physical deletion succeeds, but metadata rejects the transition.
        when(metadataService.markCorruptReplicaCleaned(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        )).thenReturn(false);

        // Act: execute cleanup.
        boolean cleaned = cleanupService.cleanupCorruptReplica(
                replicaProjection
        );

        // Assert: the service reports an unsuccessful metadata transition.
        assertFalse(cleaned);

        // Physical deletion was still attempted.
        verify(storageNodeClient).deleteChunk(
                NODE,
                OBJECT_ID,
                CHUNK_NUMBER
        );

        // Lease must still be released.
        verify(metadataService).releaseCorruptReplicaCleanup(
                OBJECT_ID,
                CHUNK_NUMBER,
                NODE_ID,
                LEASE_TOKEN
        );
    }

    @Test
    void cleanupCorruptReplica_shouldRejectUnknownStorageNode() {

        // Arrange: provide a node ID that doesn't exist in configuration.
        when(replicaProjection.getNodeId())
                .thenReturn("unknown-node");

        // Act and assert: unknown nodes cannot receive cleanup requests.
        assertThrows(
                IllegalArgumentException.class,
                () -> cleanupService.cleanupCorruptReplica(
                        replicaProjection
                )
        );

        verifyNoInteractions(healthMonitor);
        verifyNoInteractions(storageNodeClient);
        verifyNoInteractions(metadataService);
    }

    @Test
    void cleanupCorruptReplica_shouldRejectNonPositiveLeaseDuration() {

        // Arrange: node is healthy.
        givenHealthyNode();

        // Simulate an invalid cleanup lease configuration.
        ReflectionTestUtils.setField(
                cleanupService,
                "cleanupLeaseMinutes",
                0L
        );

        // Act and assert: invalid configuration must be rejected.
        assertThrows(
                IllegalStateException.class,
                () -> cleanupService.cleanupCorruptReplica(
                        replicaProjection
                )
        );

        // No cleanup operation should begin.
        verifyNoInteractions(storageNodeClient);
        verifyNoInteractions(metadataService);
    }

    // ---------------------------------------------------------
    // Test helper methods
    // ---------------------------------------------------------

    private void givenHealthyNode() {

        // Make the target storage node available.
        when(healthMonitor.getAvailableNodes())
                .thenReturn(List.of(NODE));
    }

    private void givenCleanupLease() {

        // Simulate successful cleanup lease acquisition.
        when(metadataService.claimCorruptReplicaCleanup(
                eq(OBJECT_ID),
                eq(CHUNK_NUMBER),
                eq(NODE_ID),
                any(Instant.class)
        )).thenReturn(Optional.of(LEASE_TOKEN));
    }
}