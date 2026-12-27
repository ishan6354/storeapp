package com.stranger.application.ai.rag.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import java.security.MessageDigest;

import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;


/**
 * Live integration test for:
 *
 * Java RagClient -> Python FastAPI -> OpenAI embeddings -> Qdrant.
 *
 * Requires a running Python RAG service, Redis, Qdrant
 * and a valid OpenAI embedding configuration in the RAG service.
 *
 * Only disposable identifiers and a temporary document are used.
 */
@EnabledIfEnvironmentVariable(
        named = "STOREAPP_RUN_LIVE_RAG_TESTS",
        matches = "true"
)
class RagClientLiveIndexingIntegrationTest {

    @TempDir
    Path temporaryDirectory;


    @Test
    void shouldIndexAndRetrieveDisposableDocumentThroughQdrant()
            throws Exception {

        String token = requiredEnvironmentVariable(
                "STOREAPP_RAG_SHARED_TOKEN"
        );

        String baseUrl = System.getenv("STOREAPP_RAG_BASE_URL");

        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = "http://localhost:8001";
        }

        /*
         * Every test execution gets independent identifiers.
         *
         * This prevents collisions with real StoreApp documents
         * and previous test executions.
         */
        UUID ownerId = UUID.randomUUID();
        UUID objectId = UUID.randomUUID();
        UUID aiJobId = UUID.randomUUID();
        UUID indexVersionId = UUID.randomUUID();

        int attemptNumber = 1;

        String uniqueMarker = "STOREAPP_RAG_LIVE_" + UUID.randomUUID();

        String documentText = """
                StoreApp live RAG indexing verification.

                Unique marker: %s.

                The Starling Observatory maintains a document archive
                containing telescope maintenance records.

                The observatory records equipment inspections,
                calibration procedures, component replacements,
                and operational observations.

                This disposable document verifies that StoreApp can
                upload a document to Python, generate embeddings,
                store searchable vectors in Qdrant, and retrieve
                the original document content.
                """.formatted(uniqueMarker);

        Path documentPath = temporaryDirectory.resolve(
                "storeapp-live-rag-test.txt"
        );

        Files.writeString(
                documentPath,
                documentText,
                StandardCharsets.UTF_8
        );

        byte[] documentBytes = Files.readAllBytes(documentPath);

        String checksum = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256")
                        .digest(documentBytes)
        );

        RagClient client = new RagClient(
                RestClient.builder(),
                baseUrl,
                token
        );

        int indexedChunks = -1;

        try {

            // ----------------------------------------------------
            // 1. INDEX THROUGH THE REAL JAVA HTTP CLIENT
            // ----------------------------------------------------

            RagIndexingResponse indexingResponse =
                    client.indexDocument(
                            documentPath,
                            "storeapp-live-rag-test.txt",
                            ownerId,
                            objectId,
                            aiJobId,
                            indexVersionId,
                            attemptNumber,
                            checksum,
                            documentBytes.length
                    );

            indexedChunks = indexingResponse.chunksIndexed();

            assertEquals(
                    1,
                    indexedChunks,
                    "The small test document should produce exactly one chunk."
            );

            // RagClient already validates all returned identifiers,
            // checksum, filename, attempt, source type and byte count.

            // ----------------------------------------------------
            // 2. RETRIEVE THE ACTUAL QDRANT VECTOR
            // ----------------------------------------------------

            RagRetrievalResponse retrievalResponse =
                    client.retrieve(
                            ownerId,
                            "What does the Starling Observatory archive "
                                    + "record? Include marker " + uniqueMarker,
                            List.of(
                                    new RagPublishedVersion(
                                            indexVersionId,
                                            attemptNumber
                                    )
                            ),
                            List.of(objectId),
                            5,
                            "document"
                    );

            assertFalse(
                    retrievalResponse.results().isEmpty(),
                    "The indexed document must be retrievable."
            );

            assertEquals(
                    1,
                    retrievalResponse.results().size(),
                    "Only one chunk should exist for this test document."
            );

            RagRetrievedChunk retrievedChunk =
                    retrievalResponse.results().get(0);

            assertEquals(ownerId, retrievedChunk.ownerId());
            assertEquals(objectId, retrievedChunk.objectId());
            assertEquals(indexVersionId, retrievedChunk.indexVersionId());

            assertEquals(
                    attemptNumber,
                    retrievedChunk.attemptNumber()
            );

            assertTrue(
                    retrievedChunk.text().contains(uniqueMarker),
                    "Retrieved text must contain the unique test marker."
            );

            assertEquals(
                    checksum,
                    retrievedChunk.documentChecksum()
            );

        } finally {

            /*
             * Always remove this test's indexing version.
             *
             * The Python cleanup endpoint establishes a terminal
             * lifecycle fence before deleting its Qdrant vectors.
             */
            int deletedPoints = client.deleteIndexVersion(
                    ownerId,
                    objectId,
                    indexVersionId,
                    "document"
            );

            if (indexedChunks >= 0) {

                assertEquals(
                        indexedChunks,
                        deletedPoints,
                        "All vectors created by this test must be deleted."
                );
            }
        }
    }


    private static String requiredEnvironmentVariable(String name) {

        String value = System.getenv(name);

        assertNotNull(
                value,
                name + " must be configured."
        );

        assertFalse(
                value.isBlank(),
                name + " cannot be empty."
        );

        return value;
    }
}
