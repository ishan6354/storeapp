package com.stranger.application.ai.rag.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;


@EnabledIfEnvironmentVariable(named = "STOREAPP_RUN_LIVE_RAG_TESTS", matches = "true")
class RagClientLiveRetrievalIntegrationTest {

    @Test
    void shouldRetrieveFromQdrantAndUseRedisCache() {

        String token = requiredEnvironmentVariable(
                "STOREAPP_RAG_SHARED_TOKEN"
        );

        UUID ownerId = UUID.fromString(
                requiredEnvironmentVariable("RAG_LIVE_OWNER_ID")
        );

        UUID objectId = UUID.fromString(
                requiredEnvironmentVariable("RAG_LIVE_OBJECT_ID")
        );

        UUID versionId = UUID.fromString(
                requiredEnvironmentVariable("RAG_LIVE_VERSION_ID")
        );

        String query = requiredEnvironmentVariable(
                "RAG_LIVE_QUERY"
        );

        String expectedText = requiredEnvironmentVariable(
                "RAG_LIVE_EXPECTED_TEXT"
        );

        RagClient client = new RagClient(
                RestClient.builder(),
                "http://localhost:8001",
                token
        );

        try {

            // First request: Redis cache miss.
            RagRetrievalResponse firstResponse =
                    client.retrieve(
                            ownerId,
                            query,
                            List.of(versionId),
                            List.of(objectId),
                            5,
                            "document"
                    );

            assertFalse(firstResponse.cacheHit());

            assertEquals(
                    1,
                    firstResponse.results().size()
            );

            RagRetrievedChunk firstChunk =
                    firstResponse.results().get(0);

            assertEquals(ownerId, firstChunk.ownerId());
            assertEquals(objectId, firstChunk.objectId());
            assertEquals(versionId, firstChunk.indexVersionId());

            assertEquals(
                    expectedText,
                    firstChunk.text()
            );

            // Second request: Redis cache hit.
            RagRetrievalResponse secondResponse =
                    client.retrieve(
                            ownerId,
                            query,
                            List.of(versionId),
                            List.of(objectId),
                            5,
                            "document"
                    );

            assertTrue(
                    secondResponse.cacheHit(),
                    "Second request should use Redis cache."
            );

            assertEquals(
                    firstChunk.id(),
                    secondResponse.results().get(0).id()
            );

            assertEquals(
                    expectedText,
                    secondResponse.results().get(0).text()
            );

        } finally {

            // Delete only this test's disposable Qdrant version.
            int deletedPoints = client.deleteIndexVersion(
                    ownerId,
                    objectId,
                    versionId,
                    "document"
            );

            assertEquals(1, deletedPoints);
        }
    }

    private static String requiredEnvironmentVariable(
            String name
    ) {

        String value = System.getenv(name);

        assertNotNull(value, name + " must be configured.");
        assertFalse(value.isBlank(), name + " cannot be empty.");

        return value;
    }
}