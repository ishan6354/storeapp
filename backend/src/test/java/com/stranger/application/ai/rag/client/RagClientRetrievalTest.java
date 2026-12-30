package com.stranger.application.ai.rag.client;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;
import static org.springframework.test.web.client.ExpectedCount.once;


class RagClientRetrievalTest {

    private static final String BASE_URL =
            "http://localhost:8001";

    private static final String TOKEN =
            "test-storeapp-rag-token";

    private static final UUID OWNER_ID =
            UUID.fromString(
                    "11111111-1111-1111-1111-111111111111"
            );

    private static final UUID OBJECT_ID =
            UUID.fromString(
                    "22222222-2222-2222-2222-222222222222"
            );

    private static final UUID VERSION_ID =
            UUID.fromString(
                    "33333333-3333-3333-3333-333333333333"
            );

    private static final UUID POINT_ID =
            UUID.fromString(
                    "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
            );

    private RagClient ragClient;

    private MockRestServiceServer server;

    @BeforeEach
    void setUp() {

        RestClient.Builder builder = RestClient.builder()
                .baseUrl(BASE_URL);

        server = MockRestServiceServer.bindTo(builder).build();

        ragClient = new RagClient(
                builder.build(),
                TOKEN
        );
    }

    private String validResponse(
            UUID ownerId,
            UUID objectId,
            UUID versionId
    ) {

        return """
                {
                    "results": [
                        {
                            "id": "%s",
                            "score": 0.95,
                            "owner_id": "%s",
                            "object_id": "%s",
                            "index_version_id": "%s",
                            "attempt_number": 1,
                            "document_checksum": "checksum-123",
                            "source_type": "document",
                            "filename": "report.pdf",
                            "chunk_index": 2,
                            "text": "Example retrieved document chunk.",
                            "source_locations": [
                                {
                                    "page_number": 3
                                }
                            ]
                        }
                    ],
                    "cache_hit": false
                }
                """.formatted(
                POINT_ID,
                ownerId,
                objectId,
                versionId
        );
    }

    @Test
    void shouldSendAuthenticatedRetrievalRequest() {

        server.expect(
                        once(),
                        requestTo(
                                BASE_URL + "/api/v1/rag/retrieve"
                        )
                )
                .andExpect(method(
                        org.springframework.http.HttpMethod.POST
                ))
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
                            "query": "What is in the report?",
                            "owner_id": "11111111-1111-1111-1111-111111111111",
                            "published_versions": [
                                {
                                    "index_version_id": "33333333-3333-3333-3333-333333333333",
                                    "attempt_number": 1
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
                        validResponse(
                                OWNER_ID,
                                OBJECT_ID,
                                VERSION_ID
                        ),
                        MediaType.APPLICATION_JSON
                ));

        RagRetrievalResponse response = ragClient.retrieve(
                OWNER_ID,
                "What is in the report?",
                List.of(new RagPublishedVersion(VERSION_ID, 1)),
                List.of(OBJECT_ID),
                5,
                "document"
        );

        assertFalse(response.cacheHit());
        assertEquals(1, response.results().size());

        RagRetrievedChunk chunk = response.results().get(0);

        assertEquals(POINT_ID, chunk.id());
        assertEquals(OWNER_ID, chunk.ownerId());
        assertEquals(OBJECT_ID, chunk.objectId());
        assertEquals(VERSION_ID, chunk.indexVersionId());
        assertEquals(1, chunk.attemptNumber());

        assertEquals("document", chunk.sourceType());
        assertEquals("report.pdf", chunk.filename());
        assertEquals(2, chunk.chunkIndex());

        assertEquals(
                "Example retrieved document chunk.",
                chunk.text()
        );

        assertEquals(
                3,
                chunk.sourceLocations()
                        .get(0)
                        .path("page_number")
                        .asInt()
        );

        server.verify();
    }

    @Test
    void shouldReturnCacheHitMetadata() {

        server.expect(
                        once(),
                        requestTo(
                                BASE_URL + "/api/v1/rag/retrieve"
                        )
                )
                .andRespond(withSuccess(
                        validResponse(
                                OWNER_ID,
                                OBJECT_ID,
                                VERSION_ID
                        ).replace(
                                "\"cache_hit\": false",
                                "\"cache_hit\": true"
                        ),
                        MediaType.APPLICATION_JSON
                ));

        RagRetrievalResponse response = ragClient.retrieve(
                OWNER_ID,
                "What is in the report?",
                List.of(new RagPublishedVersion(VERSION_ID, 1)),
                null,
                5,
                null
        );

        assertTrue(response.cacheHit());

        server.verify();
    }

    @Test
    void shouldRejectResultsBelongingToAnotherOwner() {

        UUID anotherOwner = UUID.randomUUID();

        server.expect(
                        once(),
                        requestTo(
                                BASE_URL + "/api/v1/rag/retrieve"
                        )
                )
                .andRespond(withSuccess(
                        validResponse(
                                anotherOwner,
                                OBJECT_ID,
                                VERSION_ID
                        ),
                        MediaType.APPLICATION_JSON
                ));

        assertThrows(
                IllegalStateException.class,
                () -> ragClient.retrieve(
                        OWNER_ID,
                        "Find the report.",
                        List.of(new RagPublishedVersion(VERSION_ID, 1)),
                        null,
                        5,
                        null
                )
        );

        server.verify();
    }

    @Test
    void shouldRejectUnrequestedIndexVersions() {

        UUID anotherVersion = UUID.randomUUID();

        server.expect(
                        once(),
                        requestTo(
                                BASE_URL + "/api/v1/rag/retrieve"
                        )
                )
                .andRespond(withSuccess(
                        validResponse(
                                OWNER_ID,
                                OBJECT_ID,
                                anotherVersion
                        ),
                        MediaType.APPLICATION_JSON
                ));

        assertThrows(
                IllegalStateException.class,
                () -> ragClient.retrieve(
                        OWNER_ID,
                        "Find the report.",
                        List.of(new RagPublishedVersion(VERSION_ID, 1)),
                        null,
                        5,
                        null
                )
        );

        server.verify();
    }

    @Test
    void shouldRejectUnavailablePythonService() {

        server.expect(
                        once(),
                        requestTo(
                                BASE_URL + "/api/v1/rag/retrieve"
                        )
                )
                .andRespond(
                        withStatus(
                                org.springframework.http.HttpStatus
                                        .SERVICE_UNAVAILABLE
                        )
                );

        assertThrows(
                IllegalStateException.class,
                () -> ragClient.retrieve(
                        OWNER_ID,
                        "Find the report.",
                        List.of(new RagPublishedVersion(VERSION_ID, 1)),
                        null,
                        5,
                        null
                )
        );

        server.verify();
    }

    @Test
    void shouldSkipRequestWhenNoPublishedVersionsExist() {

        RagRetrievalResponse response = ragClient.retrieve(
                OWNER_ID,
                "Find the report.",
                List.of(),
                null,
                5,
                null
        );

        assertNotNull(response);
        assertTrue(response.results().isEmpty());
        assertFalse(response.cacheHit());

        server.verify();
    }
}