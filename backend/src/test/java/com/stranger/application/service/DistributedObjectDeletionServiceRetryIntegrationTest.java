package com.stranger.application.service;

import com.stranger.application.config.StorageNodeProperties;
import com.stranger.application.storage.StorageNodeClient;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DistributedObjectDeletionServiceRetryIntegrationTest {

    private static final String NODE_TOKEN = "integration-test-node-token";

    private HttpServer nodeOneServer;
    private HttpServer nodeTwoServer;

    // Node 1 starts unavailable. Node 2 is always available.
    private final AtomicBoolean nodeOneAvailable = new AtomicBoolean(false);
    private final AtomicBoolean nodeTwoAvailable = new AtomicBoolean(true);

    // Track how many deletion requests each node receives.
    private final AtomicInteger nodeOneRequests = new AtomicInteger();
    private final AtomicInteger nodeTwoRequests = new AtomicInteger();

    // Record the HTTP details received by each node.
    private final AtomicReference<String> nodeOneMethod = new AtomicReference<>();
    private final AtomicReference<String> nodeTwoMethod = new AtomicReference<>();

    private final AtomicReference<String> nodeOnePath = new AtomicReference<>();
    private final AtomicReference<String> nodeTwoPath = new AtomicReference<>();

    private final AtomicReference<String> nodeOneToken = new AtomicReference<>();
    private final AtomicReference<String> nodeTwoToken = new AtomicReference<>();

    private DistributedObjectDeletionService deletionService;


    // =========================================================
    // TEST SERVER SETUP
    // =========================================================

    @BeforeEach
    void setUp() throws IOException {

        // Start the first node with controllable availability.
        nodeOneServer = startNodeServer(
                nodeOneAvailable,
                nodeOneRequests,
                nodeOneMethod,
                nodeOnePath,
                nodeOneToken
        );

        // Start the second node, which remains available.
        nodeTwoServer = startNodeServer(
                nodeTwoAvailable,
                nodeTwoRequests,
                nodeTwoMethod,
                nodeTwoPath,
                nodeTwoToken
        );

        // Use the same configuration structure as StoreApp.
        StorageNodeProperties nodeProperties =
                new StorageNodeProperties(
                        List.of(
                                new StorageNodeProperties.Node(
                                        "storage-node-1",
                                        baseUrl(nodeOneServer)
                                ),
                                new StorageNodeProperties.Node(
                                        "storage-node-2",
                                        baseUrl(nodeTwoServer)
                                )
                        ),
                        2
                );

        // Construct the real HTTP client used by StoreApp.
        StorageNodeClient storageNodeClient =
                new StorageNodeClient(
                        RestClient.builder(),
                        NODE_TOKEN
                );

        // Construct the actual distributed deletion service.
        deletionService = new DistributedObjectDeletionService(
                nodeProperties,
                storageNodeClient
        );
    }


    // =========================================================
    // TEST SERVER CLEANUP
    // =========================================================

    @AfterEach
    void tearDown() {

        // Stop both HTTP servers after the test.
        if (nodeOneServer != null) {
            nodeOneServer.stop(0);
        }

        if (nodeTwoServer != null) {
            nodeTwoServer.stop(0);
        }
    }


    // =========================================================
    // OUTAGE AND RECOVERY TEST
    // =========================================================

    @Test
    void shouldRetryDeletionAfterUnavailableNodeRecovers()
            throws IOException {

        UUID objectId = UUID.randomUUID();

        String expectedPath =
                "/internal/v1/objects/" + objectId;

        // -----------------------------------------------------
        // FIRST ATTEMPT: NODE 1 IS UNAVAILABLE
        // -----------------------------------------------------

        IOException firstFailure = assertThrows(
                IOException.class,
                () -> deletionService.deleteObjectFromAllNodes(objectId)
        );

        // The aggregate exception must identify the failed node.
        assertTrue(
                firstFailure.getMessage().contains("storage-node-1"),
                "The failure should identify storage-node-1."
        );

        // The service must continue processing Node 2.
        assertEquals(
                1,
                nodeOneRequests.get(),
                "Node 1 should receive the first deletion request."
        );

        assertEquals(
                1,
                nodeTwoRequests.get(),
                "Node 2 should still receive a deletion request."
        );

        // The original node failure should be preserved.
        assertEquals(
                1,
                firstFailure.getSuppressed().length,
                "The aggregate exception should preserve the node failure."
        );


        // -----------------------------------------------------
        // VERIFY FIRST ATTEMPT HTTP DETAILS
        // -----------------------------------------------------

        assertEquals("DELETE", nodeOneMethod.get());
        assertEquals("DELETE", nodeTwoMethod.get());

        assertEquals(expectedPath, nodeOnePath.get());
        assertEquals(expectedPath, nodeTwoPath.get());

        assertEquals(NODE_TOKEN, nodeOneToken.get());
        assertEquals(NODE_TOKEN, nodeTwoToken.get());


        // -----------------------------------------------------
        // SECOND ATTEMPT: NODE 1 HAS RECOVERED
        // -----------------------------------------------------

        // Simulate the unavailable node becoming healthy again.
        nodeOneAvailable.set(true);

        // Retry the complete distributed deletion operation.
        assertDoesNotThrow(
                () -> deletionService.deleteObjectFromAllNodes(objectId),
                "Deletion should succeed after both nodes become available."
        );


        // -----------------------------------------------------
        // VERIFY RETRY BEHAVIOUR
        // -----------------------------------------------------

        assertEquals(
                2,
                nodeOneRequests.get(),
                "Node 1 should receive the retry."
        );

        assertEquals(
                2,
                nodeTwoRequests.get(),
                "Node 2 should also receive the retry."
        );

        assertEquals(expectedPath, nodeOnePath.get());
        assertEquals(expectedPath, nodeTwoPath.get());

        assertEquals(NODE_TOKEN, nodeOneToken.get());
        assertEquals(NODE_TOKEN, nodeTwoToken.get());
    }


    // =========================================================
    // HTTP SERVER FACTORY
    // =========================================================

    private HttpServer startNodeServer(
            AtomicBoolean available,
            AtomicInteger requestCount,
            AtomicReference<String> recordedMethod,
            AtomicReference<String> recordedPath,
            AtomicReference<String> recordedToken
    ) throws IOException {

        // Bind to an available local port.
        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0),
                0
        );

        // Register the same endpoint implemented by StoreApp nodes.
        server.createContext(
                "/internal/v1/objects",
                exchange -> handleDeletionRequest(
                        exchange,
                        available,
                        requestCount,
                        recordedMethod,
                        recordedPath,
                        recordedToken
                )
        );

        server.start();

        return server;
    }


    // =========================================================
    // HTTP REQUEST HANDLER
    // =========================================================

    private void handleDeletionRequest(
            HttpExchange exchange,
            AtomicBoolean available,
            AtomicInteger requestCount,
            AtomicReference<String> recordedMethod,
            AtomicReference<String> recordedPath,
            AtomicReference<String> recordedToken
    ) throws IOException {

        // Record every request received by this node.
        requestCount.incrementAndGet();

        recordedMethod.set(exchange.getRequestMethod());

        recordedPath.set(exchange.getRequestURI().getPath());

        recordedToken.set(
                exchange.getRequestHeaders().getFirst(
                        "X-StoreApp-Node-Token"
                )
        );

        // Reject requests that do not use the expected HTTP method.
        if (!"DELETE".equals(exchange.getRequestMethod())) {

            exchange.sendResponseHeaders(405, -1);

            exchange.close();

            return;
        }

        // Return an unavailable response until this node recovers.
        int responseStatus = available.get() ? 204 : 503;

        exchange.sendResponseHeaders(responseStatus, -1);

        exchange.close();
    }


    // =========================================================
    // URL HELPER
    // =========================================================

    private String baseUrl(HttpServer server) {

        return "http://127.0.0.1:"
                + server.getAddress().getPort();
    }
}