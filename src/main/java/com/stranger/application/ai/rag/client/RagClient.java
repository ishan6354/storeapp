package com.stranger.application.ai.rag.client;


import tools.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * HTTP client for communication between StoreApp and Python RAG.
 *
 * All requests are authenticated using the internal service token.
 */
@Component
public class RagClient {

    private final RestClient restClient;
    private final String sharedToken;

    public RagClient(
            RestClient.Builder builder,

            @Value("${storeapp.rag.base-url:http://localhost:8001}")
            String baseUrl,

            @Value("${storeapp.rag.shared-token:}")
            String sharedToken
    ) {

        this.sharedToken = sharedToken;

        SimpleClientHttpRequestFactory requestFactory =
                new SimpleClientHttpRequestFactory();

        requestFactory.setConnectTimeout(Duration.ofSeconds(5));
        requestFactory.setReadTimeout(Duration.ofSeconds(30));

        this.restClient = builder.clone()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                .build();
    }
    /**
     * Allows tests to supply an already configured RestClient.
     *
     * Production uses the public constructor, which configures
     * connection and read timeouts.
     */
    RagClient(
            RestClient restClient,
            String sharedToken
    ) {
        this.restClient = restClient;
        this.sharedToken = sharedToken;
    }

    public boolean isConfigured() {
        return sharedToken != null && !sharedToken.isBlank();
    }

    /**
     * Delete exactly one indexing version from Qdrant.
     *
     * This operation is safe to retry because deleting an
     * already deleted version returns zero deleted points.
     */
    public int deleteIndexVersion(
            UUID ownerId,
            UUID objectId,
            UUID indexVersionId,
            String sourceType
    ) {

        if (!isConfigured()) {
            throw new IllegalStateException(
                    "STOREAPP_RAG_SHARED_TOKEN is not configured."
            );
        }

        Map<String, String> requestBody = Map.of(
                "owner_id", ownerId.toString(),
                "object_id", objectId.toString(),
                "index_version_id", indexVersionId.toString(),
                "source_type", sourceType
        );

        try {

            JsonNode response = restClient.post()
                    .uri("/api/v1/rag/documents/delete")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(
                            "Authorization",
                            "Bearer " + sharedToken
                    )
                    .body(requestBody)
                    .retrieve()
                    .body(JsonNode.class);

            if (response == null
                    || !"COMPLETED".equals(
                    response.path("status").asText()
            )
                    || !indexVersionId.toString().equals(
                    response.path("index_version_id").asText()
            )) {

                throw new IllegalStateException(
                        "Python RAG returned an invalid cleanup response."
                );
            }

            int deletedPoints =
                    response.path("deleted_points").asInt(-1);

            if (deletedPoints < 0) {
                throw new IllegalStateException(
                        "Python RAG returned an invalid deletion count."
                );
            }

            return deletedPoints;

        } catch (RestClientException exception) {

            throw new IllegalStateException(
                    "Unable to communicate with Python RAG.",
                    exception
            );
        }
    }
}