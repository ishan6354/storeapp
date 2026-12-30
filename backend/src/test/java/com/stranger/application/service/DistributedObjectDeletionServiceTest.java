package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.storage.StorageNodeClient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;


class DistributedObjectDeletionServiceTest {

    private StorageNodeProperties nodeProperties;

    private StorageNodeClient storageNodeClient;

    private DistributedObjectDeletionService deletionService;

    private UUID objectId;

    private StorageNodeProperties.Node node1;

    private StorageNodeProperties.Node node2;

    private StorageNodeProperties.Node node3;


    @BeforeEach
    void setUp() {

        // Create three storage nodes with distinct identities and URLs.
        node1 = new StorageNodeProperties.Node(
                "storage-node-1",
                "http://localhost:8081"
        );

        node2 = new StorageNodeProperties.Node(
                "storage-node-2",
                "http://localhost:8082"
        );

        node3 = new StorageNodeProperties.Node(
                "storage-node-3",
                "http://localhost:8083"
        );

        // Use one object ID throughout each test.
        objectId = UUID.randomUUID();

        // Mock the HTTP client so tests never contact real storage nodes.
        storageNodeClient = mock(StorageNodeClient.class);

        // Start with a valid three-node configuration.
        nodeProperties = new StorageNodeProperties(
                List.of(node1, node2, node3),
                2
        );

        deletionService = new DistributedObjectDeletionService(
                nodeProperties,
                storageNodeClient
        );
    }


    // ============================================================
    // 1. NO STORAGE NODES CONFIGURED
    // ============================================================

    @Test
    void shouldRejectDeletionWhenNoStorageNodesAreConfigured() {

        // Mock the configuration to simulate an empty node list.
        StorageNodeProperties emptyConfiguration =
                mock(StorageNodeProperties.class);

        when(emptyConfiguration.nodes()).thenReturn(List.of());

        DistributedObjectDeletionService service =
                new DistributedObjectDeletionService(
                        emptyConfiguration,
                        storageNodeClient
                );

        IOException exception = assertThrows(
                IOException.class,
                () -> service.deleteObjectFromAllNodes(objectId)
        );

        assertEquals(
                "Cannot delete distributed object. "
                        + "No storage nodes are configured.",
                exception.getMessage()
        );

        // No HTTP requests should be made.
        verifyNoInteractions(storageNodeClient);
    }


    // ============================================================
    // 2. NULL STORAGE NODE LIST
    // ============================================================

    @Test
    void shouldRejectDeletionWhenStorageNodeListIsNull() {

        // Simulate a configuration that unexpectedly returns null.
        StorageNodeProperties nullConfiguration =
                mock(StorageNodeProperties.class);

        when(nullConfiguration.nodes()).thenReturn(null);

        DistributedObjectDeletionService service =
                new DistributedObjectDeletionService(
                        nullConfiguration,
                        storageNodeClient
                );

        assertThrows(
                IOException.class,
                () -> service.deleteObjectFromAllNodes(objectId)
        );

        // No node deletion requests should be attempted.
        verifyNoInteractions(storageNodeClient);
    }


    // ============================================================
    // 3. ALL NODES DELETE SUCCESSFULLY
    // ============================================================

    @Test
    void shouldDeleteObjectFromEveryConfiguredNode() {

        // All mocked client calls succeed by default.
        assertDoesNotThrow(
                () -> deletionService.deleteObjectFromAllNodes(objectId)
        );

        // Every configured node must receive a deletion request.
        verify(storageNodeClient).deleteObject(node1, objectId);

        verify(storageNodeClient).deleteObject(node2, objectId);

        verify(storageNodeClient).deleteObject(node3, objectId);

        // Exactly three deletion requests should be made.
        verifyNoMoreInteractions(storageNodeClient);
    }


    // ============================================================
    // 4. CONTINUE WHEN THE FIRST NODE FAILS
    // ============================================================

    @Test
    void shouldContinueDeletingWhenFirstNodeFails() {

        RestClientException nodeFailure =
                new RestClientException("Node 1 is unavailable.");

        // Simulate an HTTP-client failure on the first node.
        doThrow(nodeFailure)
                .when(storageNodeClient)
                .deleteObject(node1, objectId);

        IOException exception = assertThrows(
                IOException.class,
                () -> deletionService.deleteObjectFromAllNodes(objectId)
        );

        // The overall operation must report incomplete deletion.
        assertTrue(
                exception.getMessage().contains("storage-node-1")
        );

        // The remaining nodes must still receive deletion requests.
        verify(storageNodeClient).deleteObject(node1, objectId);

        verify(storageNodeClient).deleteObject(node2, objectId);

        verify(storageNodeClient).deleteObject(node3, objectId);

        // Only one node failed, so one suppressed exception is expected.
        assertEquals(1, exception.getSuppressed().length);

        assertSame(
                nodeFailure,
                exception.getSuppressed()[0].getCause()
        );
    }


    // ============================================================
    // 5. AGGREGATE MULTIPLE NODE FAILURES
    // ============================================================

    @Test
    void shouldAggregateFailuresFromMultipleNodes() {

        RestClientException firstFailure =
                new RestClientException("Node 1 connection failed.");

        RestClientException thirdFailure =
                new RestClientException("Node 3 timed out.");

        // Simulate failures on the first and third nodes.
        doThrow(firstFailure)
                .when(storageNodeClient)
                .deleteObject(node1, objectId);

        doThrow(thirdFailure)
                .when(storageNodeClient)
                .deleteObject(node3, objectId);

        IOException exception = assertThrows(
                IOException.class,
                () -> deletionService.deleteObjectFromAllNodes(objectId)
        );

        // Both failed node IDs must appear in the final message.
        assertTrue(
                exception.getMessage().contains("storage-node-1")
        );

        assertTrue(
                exception.getMessage().contains("storage-node-3")
        );

        // The successful node must not appear in the failure message.
        assertFalse(
                exception.getMessage().contains("storage-node-2")
        );

        // Both failures must be preserved as suppressed exceptions.
        Throwable[] suppressed = exception.getSuppressed();

        assertEquals(2, suppressed.length);

        // Verify that the original exceptions are still available.
        assertSame(firstFailure, suppressed[0].getCause());

        assertSame(thirdFailure, suppressed[1].getCause());

        // Every node must still receive a deletion request.
        verify(storageNodeClient).deleteObject(node1, objectId);

        verify(storageNodeClient).deleteObject(node2, objectId);

        verify(storageNodeClient).deleteObject(node3, objectId);
    }


    // ============================================================
    // 6. ONE NODE FAILURE DOES NOT AFFECT OTHER NODES
    // ============================================================

    @Test
    void shouldAttemptRemainingNodesAfterOneNodeFails() {

        // Node 2 fails, while nodes 1 and 3 succeed.
        doThrow(new RestClientException("Node 2 unavailable."))
                .when(storageNodeClient)
                .deleteObject(node2, objectId);

        assertThrows(
                IOException.class,
                () -> deletionService.deleteObjectFromAllNodes(objectId)
        );

        // Verify that all three nodes were attempted.
        verify(storageNodeClient).deleteObject(node1, objectId);

        verify(storageNodeClient).deleteObject(node2, objectId);

        verify(storageNodeClient).deleteObject(node3, objectId);

        verifyNoMoreInteractions(storageNodeClient);
    }


    // ============================================================
    // 7. UNEXPECTED RUNTIME EXCEPTION
    // ============================================================

    @Test
    void shouldPropagateUnexpectedRuntimeException() {

        RuntimeException unexpectedFailure =
                new IllegalStateException("Unexpected application failure.");

        // The implementation catches RestClientException only.
        doThrow(unexpectedFailure)
                .when(storageNodeClient)
                .deleteObject(node1, objectId);

        RuntimeException exception = assertThrows(
                RuntimeException.class,
                () -> deletionService.deleteObjectFromAllNodes(objectId)
        );

        assertSame(unexpectedFailure, exception);

        /*
         * The current implementation does not catch arbitrary
         * RuntimeExceptions.
         *
         * Therefore, execution stops at the first unexpected
         * RuntimeException rather than continuing to other nodes.
         */
        verify(storageNodeClient).deleteObject(node1, objectId);

        verify(storageNodeClient, never())
                .deleteObject(node2, objectId);

        verify(storageNodeClient, never())
                .deleteObject(node3, objectId);
    }
}