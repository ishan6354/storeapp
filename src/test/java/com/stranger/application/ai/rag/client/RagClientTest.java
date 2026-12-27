package com.stranger.application.ai.rag.client;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;
import static org.springframework.test.web.client.ExpectedCount.once;


class RagClientTest {

    private static final String BASE_URL =
            "http://localhost:8001";

    private static final String TOKEN =
            "test-storeapp-rag-token";

    private static final UUID OWNER_ID =
            UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID OBJECT_ID =
            UUID.fromString("22222222-2222-2222-2222-222222222222");

    private static final UUID VERSION_ID =
            UUID.fromString("33333333-3333-3333-3333-333333333333");

    private static final UUID AI_JOB_ID =
            UUID.fromString("44444444-4444-4444-4444-444444444444");

    private RagClient ragClient;

    private MockRestServiceServer server;

    @TempDir
    private Path tempDirectory;

    @BeforeEach
    void setUp() {

        RestClient.Builder builder = RestClient.builder()
                .baseUrl(BASE_URL);

        // Attach the mock HTTP server before building RestClient.
        server = MockRestServiceServer.bindTo(builder).build();

        // Supply the mock-configured client to RagClient.
        ragClient = new RagClient(
                builder.build(),
                TOKEN
        );
    }

    @Test
    void shouldSendAuthenticatedVersionDeletionRequest() {

        server.expect(once(),
                        requestTo(
                                BASE_URL +
                                        "/api/v1/rag/documents/delete"
                        )
                )
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(
                        "Authorization",
                        "Bearer " + TOKEN
                ))
                .andExpect(content().contentTypeCompatibleWith(
                        MediaType.APPLICATION_JSON
                ))
                .andExpect(content().json(
                        """
                        {
                            "owner_id": "11111111-1111-1111-1111-111111111111",
                            "object_id": "22222222-2222-2222-2222-222222222222",
                            "index_version_id": "33333333-3333-3333-3333-333333333333",
                            "source_type": "document"
                        }
                        """
                ))
                .andRespond(withSuccess(
                        """
                        {
                            "index_version_id":
                                "33333333-3333-3333-3333-333333333333",
                            "deleted_points": 5,
                            "status": "COMPLETED"
                        }
                        """,
                        MediaType.APPLICATION_JSON
                ));

        int deletedPoints = ragClient.deleteIndexVersion(
                OWNER_ID,
                OBJECT_ID,
                VERSION_ID,
                "document"
        );

        assertEquals(5, deletedPoints);

        server.verify();
    }

    @Test
    void shouldAcceptIdempotentDeletionWithZeroPoints() {

        server.expect(once(),
                        requestTo(
                                BASE_URL +
                                        "/api/v1/rag/documents/delete"
                        )
                )
                .andRespond(withSuccess(
                        """
                        {
                            "index_version_id":
                                "33333333-3333-3333-3333-333333333333",
                            "deleted_points": 0,
                            "status": "COMPLETED"
                        }
                        """,
                        MediaType.APPLICATION_JSON
                ));

        int deletedPoints = ragClient.deleteIndexVersion(
                OWNER_ID,
                OBJECT_ID,
                VERSION_ID,
                "document"
        );

        assertEquals(0, deletedPoints);

        server.verify();
    }

    @Test
    void shouldRejectResponseForDifferentIndexVersion() {

        server.expect(once(),
                        requestTo(
                                BASE_URL +
                                        "/api/v1/rag/documents/delete"
                        )
                )
                .andRespond(withSuccess(
                        """
                        {
                            "index_version_id":
                                "44444444-4444-4444-4444-444444444444",
                            "deleted_points": 2,
                            "status": "COMPLETED"
                        }
                        """,
                        MediaType.APPLICATION_JSON
                ));

        assertThrows(
                IllegalStateException.class,
                () -> ragClient.deleteIndexVersion(
                        OWNER_ID,
                        OBJECT_ID,
                        VERSION_ID,
                        "document"
                )
        );

        server.verify();
    }

    @Test
    void shouldRejectUnavailablePythonService() {

        server.expect(once(),
                        requestTo(
                                BASE_URL +
                                        "/api/v1/rag/documents/delete"
                        )
                )
                .andRespond(withStatus(
                        HttpStatus.SERVICE_UNAVAILABLE
                ));

        assertThrows(
                IllegalStateException.class,
                () -> ragClient.deleteIndexVersion(
                        OWNER_ID,
                        OBJECT_ID,
                        VERSION_ID,
                        "document"
                )
        );

        server.verify();
    }

    @Test
    void shouldSendExactPublishedVersionAttemptAndParseIt() {

        server.expect(
                        once(),
                        requestTo(BASE_URL + "/api/v1/rag/retrieve")
                )
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(
                        "Authorization",
                        "Bearer " + TOKEN
                ))
                .andExpect(content().json(
                        """
                        {
                            "query": "summarize my documents",
                            "owner_id": "11111111-1111-1111-1111-111111111111",
                            "published_versions": [
                                {
                                    "index_version_id": "33333333-3333-3333-3333-333333333333",
                                    "attempt_number": 2
                                }
                            ],
                            "object_ids": [
                                "22222222-2222-2222-2222-222222222222"
                            ],
                            "top_k": 5,
                            "source_type": "document"
                        }
                        """
                ))
                .andRespond(withSuccess(
                        """
                        {
                            "results": [
                                {
                                    "id": "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
                                    "score": 0.98,
                                    "owner_id": "11111111-1111-1111-1111-111111111111",
                                    "object_id": "22222222-2222-2222-2222-222222222222",
                                    "index_version_id": "33333333-3333-3333-3333-333333333333",
                                    "attempt_number": 2,
                                    "source_type": "document",
                                    "text": "Published attempt content.",
                                    "source_locations": []
                                }
                            ],
                            "cache_hit": false
                        }
                        """,
                        MediaType.APPLICATION_JSON
                ));

        RagRetrievalResponse response = ragClient.retrieve(
                OWNER_ID,
                "summarize my documents",
                List.of(new RagPublishedVersion(VERSION_ID, 2)),
                List.of(OBJECT_ID),
                5,
                "document"
        );

        assertEquals(1, response.results().size());
        assertEquals(2, response.results().get(0).attemptNumber());

        server.verify();
    }

    @Test
    void shouldRejectChunkFromDifferentPublishedAttempt() {

        server.expect(
                        once(),
                        requestTo(BASE_URL + "/api/v1/rag/retrieve")
                )
                .andRespond(withSuccess(
                        """
                        {
                            "results": [
                                {
                                    "id": "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
                                    "score": 0.98,
                                    "owner_id": "11111111-1111-1111-1111-111111111111",
                                    "object_id": "22222222-2222-2222-2222-222222222222",
                                    "index_version_id": "33333333-3333-3333-3333-333333333333",
                                    "attempt_number": 1,
                                    "source_type": "document",
                                    "text": "Stale attempt content.",
                                    "source_locations": []
                                }
                            ],
                            "cache_hit": false
                        }
                        """,
                        MediaType.APPLICATION_JSON
                ));

        assertThrows(
                IllegalStateException.class,
                () -> ragClient.retrieve(
                        OWNER_ID,
                        "summarize my documents",
                        List.of(new RagPublishedVersion(VERSION_ID, 2)),
                        List.of(OBJECT_ID),
                        5,
                        "document"
                )
        );

        server.verify();
    }

    @Test
    void shouldRejectMissingSharedToken() {

        RagClient unconfiguredClient = new RagClient(
                RestClient.builder(),
                BASE_URL,
                ""
        );

        assertThrows(
                IllegalStateException.class,
                () -> unconfiguredClient.deleteIndexVersion(
                        OWNER_ID,
                        OBJECT_ID,
                        VERSION_ID,
                        "document"
                )
        );
    }

    private String indexingResponse(
            int attemptNumber,
            String checksum,
            long bytes
    ) {

        return "{"
                + "\"owner_id\":\"" + OWNER_ID + "\","
                + "\"object_id\":\"" + OBJECT_ID + "\","
                + "\"ai_job_id\":\"" + AI_JOB_ID + "\","
                + "\"index_version_id\":\"" + VERSION_ID + "\","
                + "\"attempt_number\":" + attemptNumber + ","
                + "\"filename\":\"notes.txt\","
                + "\"document_checksum\":\"" + checksum + "\","
                + "\"chunks_indexed\":4,"
                + "\"bytes_indexed\":" + bytes + ","
                + "\"source_type\":\"document\","
                + "\"status\":\"COMPLETED\""
                + "}";
    }


    @Test
    void shouldUploadDocumentAndValidateIndexingResponse()
            throws Exception {

        Path document = tempDirectory.resolve("notes.txt");
        Files.writeString(document, "RAG indexing test document.");

        long expectedBytes = Files.size(document);
        String checksum = "a".repeat(64);

        server.expect(
                        once(),
                        requestTo(BASE_URL + "/api/v1/rag/documents/index")
                )
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(
                        "Authorization",
                        "Bearer " + TOKEN
                ))
                .andExpect(content().contentTypeCompatibleWith(
                        MediaType.MULTIPART_FORM_DATA
                ))
                .andExpect(content().string(
                        org.hamcrest.Matchers.allOf(
                                org.hamcrest.Matchers.containsString(
                                        "name=\"document\""
                                ),
                                org.hamcrest.Matchers.containsString(
                                        "filename=\"notes.txt\""
                                ),
                                org.hamcrest.Matchers.containsString(
                                        OWNER_ID.toString()
                                ),
                                org.hamcrest.Matchers.containsString(
                                        OBJECT_ID.toString()
                                ),
                                org.hamcrest.Matchers.containsString(
                                        AI_JOB_ID.toString()
                                ),
                                org.hamcrest.Matchers.containsString(
                                        VERSION_ID.toString()
                                ),
                                org.hamcrest.Matchers.containsString(
                                        checksum
                                )
                        )
                ))
                .andRespond(withSuccess(
                        indexingResponse(2, checksum, expectedBytes),
                        MediaType.APPLICATION_JSON
                ));

        RagIndexingResponse response = ragClient.indexDocument(
                document,
                "notes.txt",
                OWNER_ID,
                OBJECT_ID,
                AI_JOB_ID,
                VERSION_ID,
                2,
                checksum,
                expectedBytes
        );

        assertEquals(OWNER_ID, response.ownerId());
        assertEquals(OBJECT_ID, response.objectId());
        assertEquals(AI_JOB_ID, response.aiJobId());
        assertEquals(VERSION_ID, response.indexVersionId());
        assertEquals(2, response.attemptNumber());
        assertEquals(4, response.chunksIndexed());
        assertEquals(expectedBytes, response.bytesIndexed());
        assertEquals("COMPLETED", response.status());

        server.verify();
    }


    @Test
    void shouldRejectIndexingResponseWithDifferentAttempt()
            throws Exception {

        Path document = tempDirectory.resolve("notes.txt");
        Files.writeString(document, "Test document.");

        long expectedBytes = Files.size(document);
        String checksum = "a".repeat(64);

        server.expect(
                        once(),
                        requestTo(BASE_URL + "/api/v1/rag/documents/index")
                )
                .andRespond(withSuccess(
                        indexingResponse(1, checksum, expectedBytes),
                        MediaType.APPLICATION_JSON
                ));

        assertThrows(
                IllegalStateException.class,
                () -> ragClient.indexDocument(
                        document,
                        "notes.txt",
                        OWNER_ID,
                        OBJECT_ID,
                        AI_JOB_ID,
                        VERSION_ID,
                        2,
                        checksum,
                        expectedBytes
                )
        );

        server.verify();
    }


    @Test
    void shouldRejectDocumentWhenActualSizeDiffersFromExpectedSize()
            throws Exception {

        Path document = tempDirectory.resolve("notes.txt");
        Files.writeString(document, "Test document.");

        assertThrows(
                IllegalArgumentException.class,
                () -> ragClient.indexDocument(
                        document,
                        "notes.txt",
                        OWNER_ID,
                        OBJECT_ID,
                        AI_JOB_ID,
                        VERSION_ID,
                        1,
                        "a".repeat(64),
                        9999
                )
        );

        server.verify();
    }


    @Test
    void shouldRejectIndexingWhenSharedTokenIsMissing()
            throws Exception {

        RagClient unconfiguredClient = new RagClient(
                RestClient.builder()
                        .baseUrl(BASE_URL)
                        .build(),
                ""
        );

        Path document = tempDirectory.resolve("notes.txt");
        Files.writeString(document, "Test document.");

        assertThrows(
                IllegalStateException.class,
                () -> unconfiguredClient.indexDocument(
                        document,
                        "notes.txt",
                        OWNER_ID,
                        OBJECT_ID,
                        AI_JOB_ID,
                        VERSION_ID,
                        1,
                        "a".repeat(64),
                        Files.size(document)
                )
        );
    }


    @Test
    void shouldRejectInvalidIndexingResponseChecksum()
            throws Exception {

        Path document = tempDirectory.resolve("notes.txt");
        Files.writeString(document, "Test document.");

        long expectedBytes = Files.size(document);
        String checksum = "a".repeat(64);

        server.expect(
                        once(),
                        requestTo(BASE_URL + "/api/v1/rag/documents/index")
                )
                .andRespond(withSuccess(
                        indexingResponse(
                                1,
                                "b".repeat(64),
                                expectedBytes
                        ),
                        MediaType.APPLICATION_JSON
                ));

        assertThrows(
                IllegalStateException.class,
                () -> ragClient.indexDocument(
                        document,
                        "notes.txt",
                        OWNER_ID,
                        OBJECT_ID,
                        AI_JOB_ID,
                        VERSION_ID,
                        1,
                        checksum,
                        expectedBytes
                )
        );

        server.verify();
    }

}