package com.stranger.application.ai.rag.client;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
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

    private RagClient ragClient;

    private MockRestServiceServer server;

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
}