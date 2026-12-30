package com.stranger.application.ai.rag.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.web.client.RestClient;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Tests the actual Java-to-Python-to-Qdrant communication.
 *
 * Requires:
 * - Running Python RAG service.
 * - Running Qdrant service.
 * - A disposable Qdrant point created for this test.
 */
@EnabledIfEnvironmentVariable(named = "STOREAPP_RUN_LIVE_RAG_TESTS", matches = "true")
class RagClientLiveIntegrationTest {

    @Test
    void shouldDeleteDisposableQdrantVersionThroughPython() {

        String token = System.getenv("STOREAPP_RAG_SHARED_TOKEN");

        assertNotNull(
                token,
                "STOREAPP_RAG_SHARED_TOKEN must be configured."
        );

        UUID ownerId = UUID.fromString(
                System.getenv("RAG_TEST_OWNER_ID")
        );

        UUID objectId = UUID.fromString(
                System.getenv("RAG_TEST_OBJECT_ID")
        );

        UUID versionId = UUID.fromString(
                System.getenv("RAG_TEST_VERSION_ID")
        );

        RagClient client = new RagClient(
                RestClient.builder(),
                "http://localhost:8001",
                token
        );

        int deletedPoints = client.deleteIndexVersion(
                ownerId,
                objectId,
                versionId,
                "document"
        );

        assertEquals(
                1,
                deletedPoints,
                "Exactly one disposable Qdrant point should be deleted."
        );
    }
}