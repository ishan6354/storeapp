package com.stranger.application.ai.rag.client;

import tools.jackson.databind.JsonNode;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * HTTP client for communication between StoreApp and Python RAG.
 *
 * All requests use the internal shared Bearer token.
 */
@Component
public class RagClient {

    private final RestClient restClient;
    private final String sharedToken;

    @Autowired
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
     * Allows tests to provide a configured RestClient.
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
     * Safe to retry because an already deleted version
     * returns zero deleted points.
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

    /**
     * Retrieve document chunks from Python RAG.
     *
     * Owner and published-version filters are sent explicitly.
     * Returned chunks are checked against those same filters.
     */
    public RagRetrievalResponse retrieve(
            UUID ownerId,
            String query,
            List<UUID> indexVersionIds,
            List<UUID> objectIds,
            int topK,
            String sourceType
    ) {

        if (!isConfigured()) {
            throw new IllegalStateException(
                    "STOREAPP_RAG_SHARED_TOKEN is not configured."
            );
        }

        Objects.requireNonNull(ownerId, "Owner ID is required.");
        Objects.requireNonNull(indexVersionIds,
                "Published index version IDs are required.");

        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException(
                    "Retrieval query cannot be empty."
            );
        }

        if (topK < 1 || topK > 100) {
            throw new IllegalArgumentException(
                    "topK must be between 1 and 100."
            );
        }

        if (sourceType != null
                && !sourceType.equals("document")
                && !sourceType.equals("image")) {

            throw new IllegalArgumentException(
                    "Invalid retrieval source type."
            );
        }

        List<UUID> versions = List.copyOf(
                new LinkedHashSet<>(indexVersionIds)
        );

        List<UUID> objects = objectIds == null
                ? null
                : List.copyOf(new LinkedHashSet<>(objectIds));

        // Never perform unrestricted retrieval.
        if (versions.isEmpty()
                || (objects != null && objects.isEmpty())) {

            return new RagRetrievalResponse(
                    List.of(),
                    false
            );
        }

        Map<String, Object> requestBody = new LinkedHashMap<>();

        requestBody.put("query", query.trim());
        requestBody.put("owner_id", ownerId.toString());

        requestBody.put(
                "index_version_ids",
                versions.stream()
                        .map(UUID::toString)
                        .toList()
        );

        requestBody.put(
                "object_ids",
                objects == null
                        ? null
                        : objects.stream()
                                .map(UUID::toString)
                                .toList()
        );

        requestBody.put("top_k", topK);
        requestBody.put("source_type", sourceType);

        try {

            JsonNode response = restClient.post()
                    .uri("/api/v1/rag/retrieve")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(
                            "Authorization",
                            "Bearer " + sharedToken
                    )
                    .body(requestBody)
                    .retrieve()
                    .body(JsonNode.class);

            return parseRetrievalResponse(
                    response,
                    ownerId,
                    versions,
                    objects,
                    topK,
                    sourceType
            );

        } catch (RestClientException exception) {

            throw new IllegalStateException(
                    "Unable to retrieve documents from Python RAG.",
                    exception
            );
        }
    }

    private RagRetrievalResponse parseRetrievalResponse(
            JsonNode response,
            UUID expectedOwnerId,
            List<UUID> expectedVersionIds,
            List<UUID> expectedObjectIds,
            int topK,
            String expectedSourceType
    ) {

        if (response == null
                || !response.path("results").isArray()
                || !response.path("cache_hit").isBoolean()) {

            throw invalidRetrievalResponse(
                    "Missing results or cache_hit."
            );
        }

        JsonNode resultNodes = response.path("results");

        if (resultNodes.size() > topK) {
            throw invalidRetrievalResponse(
                    "Python RAG returned more results than requested."
            );
        }

        Set<UUID> allowedVersions = Set.copyOf(expectedVersionIds);

        Set<UUID> allowedObjects = expectedObjectIds == null
                ? null
                : Set.copyOf(expectedObjectIds);

        List<RagRetrievedChunk> results = new ArrayList<>();

        for (JsonNode result : resultNodes) {

            UUID pointId = requiredUuid(result, "id");
            UUID ownerId = requiredUuid(result, "owner_id");
            UUID objectId = requiredUuid(result, "object_id");
            UUID versionId = requiredUuid(
                    result,
                    "index_version_id"
            );

            if (!expectedOwnerId.equals(ownerId)) {
                throw invalidRetrievalResponse(
                        "A result belongs to another owner."
                );
            }

            if (!allowedVersions.contains(versionId)) {
                throw invalidRetrievalResponse(
                        "A result belongs to an unpublished or unrequested version."
                );
            }

            if (allowedObjects != null
                    && !allowedObjects.contains(objectId)) {

                throw invalidRetrievalResponse(
                        "A result belongs to an unrequested object."
                );
            }

            String returnedSourceType = requiredText(
                    result,
                    "source_type"
            );

            if (expectedSourceType != null
                    && !expectedSourceType.equals(returnedSourceType)) {

                throw invalidRetrievalResponse(
                        "A result has an unexpected source type."
                );
            }

            if (!returnedSourceType.equals("document")
                    && !returnedSourceType.equals("image")) {

                throw invalidRetrievalResponse(
                        "A result has an invalid source type."
                );
            }

            JsonNode scoreNode = result.path("score");

            if (!scoreNode.isNumber()
                    || !Double.isFinite(scoreNode.asDouble())) {

                throw invalidRetrievalResponse(
                        "A result has an invalid score."
                );
            }

            String text = requiredText(result, "text");

            String checksum = optionalText(
                    result,
                    "document_checksum"
            );

            String filename = optionalText(
                    result,
                    "filename"
            );

            Integer chunkIndex = optionalInteger(
                    result,
                    "chunk_index"
            );

            List<JsonNode> sourceLocations =
                    parseSourceLocations(result);

            results.add(
                    new RagRetrievedChunk(
                            pointId,
                            scoreNode.asDouble(),
                            ownerId,
                            objectId,
                            versionId,
                            checksum,
                            returnedSourceType,
                            filename,
                            chunkIndex,
                            text,
                            sourceLocations
                    )
            );
        }

        return new RagRetrievalResponse(
                results,
                response.path("cache_hit").asBoolean()
        );
    }

    private List<JsonNode> parseSourceLocations(JsonNode result) {

        JsonNode locations = result.path("source_locations");

        if (locations.isMissingNode() || locations.isNull()) {
            return List.of();
        }

        if (!locations.isArray()) {
            throw invalidRetrievalResponse(
                    "Invalid source_locations."
            );
        }

        List<JsonNode> parsed = new ArrayList<>();

        for (JsonNode location : locations) {
            parsed.add(location.deepCopy());
        }

        return List.copyOf(parsed);
    }

    private UUID requiredUuid(
            JsonNode node,
            String field
    ) {

        String value = requiredText(node, field);

        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException exception) {
            throw invalidRetrievalResponse(
                    "Invalid UUID in field " + field + "."
            );
        }
    }

    private String requiredText(
            JsonNode node,
            String field
    ) {

        JsonNode value = node.path(field);

        if (!value.isTextual()) {
            throw invalidRetrievalResponse(
                    "Missing or invalid field " + field + "."
            );
        }

        return value.asText();
    }

    private String optionalText(
            JsonNode node,
            String field
    ) {

        JsonNode value = node.path(field);

        if (value.isMissingNode() || value.isNull()) {
            return null;
        }

        if (!value.isTextual()) {
            throw invalidRetrievalResponse(
                    "Invalid optional field " + field + "."
            );
        }

        return value.asText();
    }

    private Integer optionalInteger(
            JsonNode node,
            String field
    ) {

        JsonNode value = node.path(field);

        if (value.isMissingNode() || value.isNull()) {
            return null;
        }

        if (!value.isIntegralNumber()) {
            throw invalidRetrievalResponse(
                    "Invalid integer field " + field + "."
            );
        }

        return value.asInt();
    }

    private IllegalStateException invalidRetrievalResponse(
            String message
    ) {

        return new IllegalStateException(
                "Python RAG returned an invalid retrieval response: "
                        + message
        );
    }
}