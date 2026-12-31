package com.stranger.application.ai.rag.client;

import tools.jackson.databind.JsonNode;

import org.springframework.core.io.FileSystemResource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HTTP client for communication between StoreApp and Python RAG.
 *
 * All requests use the internal shared Bearer token.
 */
@Component
public class RagClient {

    private final RestClient restClient;
    private final RestClient indexingRestClient;
    private final RestClient answerRestClient;
    private final String sharedToken;

    @Autowired
    public RagClient(
            RestClient.Builder builder,

            @Value("${storeapp.rag.base-url:http://localhost:8001}")
            String baseUrl,

            @Value("${storeapp.rag.shared-token:}")
            String sharedToken,

            @Value("${storeapp.rag.indexing-read-timeout-seconds:600}")
            long indexingReadTimeoutSeconds,

            @Value("${storeapp.rag.answer-read-timeout-seconds:180}")
            long answerReadTimeoutSeconds
    ) {

        if (indexingReadTimeoutSeconds <= 0) {
            throw new IllegalArgumentException(
                    "RAG indexing read timeout must be positive."
            );
        }

        if (answerReadTimeoutSeconds <= 0) {
            throw new IllegalArgumentException(
                    "RAG answer read timeout must be positive."
            );
        }

        this.sharedToken = sharedToken;

        // Normal retrieval and deletion client.
        SimpleClientHttpRequestFactory requestFactory =
                new SimpleClientHttpRequestFactory();

        requestFactory.setConnectTimeout(Duration.ofSeconds(5));
        requestFactory.setReadTimeout(Duration.ofSeconds(30));

        this.restClient = builder.clone()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                .build();

        // Document indexing client.
        SimpleClientHttpRequestFactory indexingRequestFactory =
                new SimpleClientHttpRequestFactory();

        indexingRequestFactory.setConnectTimeout(Duration.ofSeconds(5));

        indexingRequestFactory.setReadTimeout(
                Duration.ofSeconds(indexingReadTimeoutSeconds)
        );

        this.indexingRestClient = builder.clone()
                .baseUrl(baseUrl)
                .requestFactory(indexingRequestFactory)
                .build();

        // LLM answer-generation client.
        SimpleClientHttpRequestFactory answerRequestFactory =
                new SimpleClientHttpRequestFactory();

        answerRequestFactory.setConnectTimeout(Duration.ofSeconds(5));

        answerRequestFactory.setReadTimeout(
                Duration.ofSeconds(answerReadTimeoutSeconds)
        );

        this.answerRestClient = builder.clone()
                .baseUrl(baseUrl)
                .requestFactory(answerRequestFactory)
                .build();
    }

    /**
     * Compatibility constructor for existing tests and callers.
     */
    public RagClient(
            RestClient.Builder builder,
            String baseUrl,
            String sharedToken,
            long indexingReadTimeoutSeconds
    ) {
        this(
                builder,
                baseUrl,
                sharedToken,
                indexingReadTimeoutSeconds,
                180L
        );
    }

    /**
     * Compatibility constructor with default timeouts.
     */
    public RagClient(
            RestClient.Builder builder,
            String baseUrl,
            String sharedToken
    ) {
        this(
                builder,
                baseUrl,
                sharedToken,
                600L,
                180L
        );
    }

    /**
     * Allows tests to provide a configured RestClient.
     */
    RagClient(
            RestClient restClient,
            String sharedToken
    ) {
        this.restClient = restClient;
        this.indexingRestClient = restClient;
        this.answerRestClient = restClient;
        this.sharedToken = sharedToken;
    }

    public boolean isConfigured() {
        return sharedToken != null && !sharedToken.isBlank();
    }


    /**
     * Uploads one document to the Python RAG indexing endpoint.
     *
     * The request is file-backed so the document is not loaded
     * completely into Java heap memory.
     *
     * The response is checked against the original request before
     * it can be used by the indexing worker.
     */
    public RagIndexingResponse indexDocument(
            Path documentPath,
            String filename,
            UUID ownerId,
            UUID objectId,
            UUID aiJobId,
            UUID indexVersionId,
            int attemptNumber,
            String documentChecksum,
            long expectedBytes
    ) {

        if (!isConfigured()) {
            throw new IllegalStateException(
                    "STOREAPP_RAG_SHARED_TOKEN is not configured."
            );
        }

        if (documentPath == null
                || ownerId == null
                || objectId == null
                || aiJobId == null
                || indexVersionId == null) {

            throw new IllegalArgumentException(
                    "Document path and all indexing identifiers are required."
            );
        }

        if (attemptNumber < 1) {
            throw new IllegalArgumentException(
                    "Indexing attempt number must be positive."
            );
        }

        if (expectedBytes <= 0) {
            throw new IllegalArgumentException(
                    "Expected document size must be positive."
            );
        }

        if (filename == null
                || filename.isBlank()
                || filename.length() > 255
                || filename.equals(".")
                || filename.equals("..")
                || filename.contains("/")
                || filename.contains("\\")
                || filename.indexOf('\0') >= 0
                || filename.indexOf('\r') >= 0
                || filename.indexOf('\n') >= 0) {

            throw new IllegalArgumentException(
                    "Invalid original document filename."
            );
        }

        String normalizedFilename =
                filename.toLowerCase(Locale.ROOT);

        int extensionSeparator = normalizedFilename.lastIndexOf('.');

        if (extensionSeparator <= 0) {
            throw new IllegalArgumentException(
                    "Document must have a supported extension."
            );
        }

        String extension =
                normalizedFilename.substring(extensionSeparator + 1);

        if (!extension.equals("pdf")
                && !extension.equals("txt")
                && !extension.equals("md")) {

            throw new IllegalArgumentException(
                    "Only PDF, TXT and Markdown documents are supported."
            );
        }

        if (documentChecksum == null
                || !documentChecksum.matches("[0-9a-fA-F]{64}")) {

            throw new IllegalArgumentException(
                    "A valid SHA-256 document checksum is required."
            );
        }

        if (!Files.isRegularFile(documentPath)) {
            throw new IllegalArgumentException(
                    "Document path does not reference a regular file."
            );
        }

        final long actualBytes;

        try {
            actualBytes = Files.size(documentPath);
        } catch (IOException exception) {
            throw new IllegalStateException(
                    "Unable to inspect the document before indexing.",
                    exception
            );
        }

        if (actualBytes <= 0 || actualBytes != expectedBytes) {
            throw new IllegalArgumentException(
                    "Temporary document size does not match StoreApp metadata."
            );
        }

        String normalizedChecksum =
                documentChecksum.toLowerCase(Locale.ROOT);

        MultipartBodyBuilder bodyBuilder =
                new MultipartBodyBuilder();

        bodyBuilder.part(
                "document",
                new FileSystemResource(documentPath)
        )
                .filename(filename)
                .contentType(MediaType.APPLICATION_OCTET_STREAM);

        bodyBuilder.part("owner_id", ownerId.toString());
        bodyBuilder.part("object_id", objectId.toString());
        bodyBuilder.part("ai_job_id", aiJobId.toString());
        bodyBuilder.part("index_version_id", indexVersionId.toString());
        bodyBuilder.part("attempt_number", attemptNumber);
        bodyBuilder.part("document_checksum", normalizedChecksum);
        bodyBuilder.part("source_type", "document");

        try {

            JsonNode response = indexingRestClient.post()
                    .uri("/api/v1/rag/documents/index")
                    .contentType(MediaType.MULTIPART_FORM_DATA)
                    .header(
                            "Authorization",
                            "Bearer " + sharedToken
                    )
                    .body(bodyBuilder.build())
                    .retrieve()
                    .body(JsonNode.class);

            return parseIndexingResponse(
                    response,
                    ownerId,
                    objectId,
                    aiJobId,
                    indexVersionId,
                    attemptNumber,
                    filename,
                    normalizedChecksum,
                    expectedBytes,
                    "document"
            );

        } catch (RestClientException exception) {

            throw new IllegalStateException(
                    "Unable to index the document using Python RAG.",
                    exception
            );
        }
    }

    /**
     * Sends an internally generated VLM description to Python RAG.
     *
     * The original image is never downloaded or uploaded by this method.
     * Only the internal description and trusted StoreApp metadata are sent.
     */
    public RagIndexingResponse indexImageDescription(
            String description,
            String filename,
            UUID ownerId,
            UUID objectId,
            UUID aiJobId,
            UUID indexVersionId,
            int attemptNumber,
            String imageChecksum
    ) {

        if (!isConfigured()) {
            throw new IllegalStateException(
                    "STOREAPP_RAG_SHARED_TOKEN is not configured."
            );
        }

        if (ownerId == null
                || objectId == null
                || aiJobId == null
                || indexVersionId == null) {

            throw new IllegalArgumentException(
                    "All image-indexing identifiers are required."
            );
        }

        if (attemptNumber < 1) {
            throw new IllegalArgumentException(
                    "Image indexing attempt number must be positive."
            );
        }

        if (filename == null
                || filename.isBlank()
                || filename.length() > 255
                || filename.equals(".")
                || filename.equals("..")
                || filename.contains("/")
                || filename.contains("\\")
                || filename.indexOf('\0') >= 0
                || filename.indexOf('\r') >= 0
                || filename.indexOf('\n') >= 0) {

            throw new IllegalArgumentException(
                    "Invalid original image filename."
            );
        }

        if (imageChecksum == null
                || !imageChecksum.matches("[0-9a-fA-F]{64}")) {

            throw new IllegalArgumentException(
                    "A valid SHA-256 image checksum is required."
            );
        }

        if (description == null) {
            throw new IllegalArgumentException(
                    "VLM image description is required."
            );
        }

        // Normalize before calculating bytes because Python also strips it.
        String normalizedDescription = description.strip();

        if (normalizedDescription.isBlank()) {
            throw new IllegalArgumentException(
                    "VLM image description cannot be empty."
            );
        }

        if (normalizedDescription.codePointCount(
                0,
                normalizedDescription.length()
        ) > 100_000) {

            throw new IllegalArgumentException(
                    "VLM image description exceeds the permitted size."
            );
        }

        long descriptionBytes = normalizedDescription
                .getBytes(StandardCharsets.UTF_8)
                .length;

        if (descriptionBytes <= 0) {
            throw new IllegalArgumentException(
                    "VLM image description cannot be empty."
            );
        }

        String normalizedChecksum =
                imageChecksum.toLowerCase(Locale.ROOT);

        Map<String, Object> requestBody = new LinkedHashMap<>();

        requestBody.put("owner_id", ownerId.toString());
        requestBody.put("object_id", objectId.toString());
        requestBody.put("ai_job_id", aiJobId.toString());
        requestBody.put("index_version_id", indexVersionId.toString());
        requestBody.put("attempt_number", attemptNumber);
        requestBody.put("filename", filename);
        requestBody.put("document_checksum", normalizedChecksum);
        requestBody.put("description", normalizedDescription);

        try {

            JsonNode response = indexingRestClient.post()
                    .uri("/api/v1/rag/images/index")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(
                            "Authorization",
                            "Bearer " + sharedToken
                    )
                    .body(requestBody)
                    .retrieve()
                    .body(JsonNode.class);

            return parseIndexingResponse(
                    response,
                    ownerId,
                    objectId,
                    aiJobId,
                    indexVersionId,
                    attemptNumber,
                    filename,
                    normalizedChecksum,
                    descriptionBytes,
                    "image"
            );

        } catch (RestClientException exception) {

            throw new IllegalStateException(
                    "Unable to index the image description using Python RAG.",
                    exception
            );
        }
    }

    /**
     * Validates the Python indexing response against the submitted request.
     */
    private RagIndexingResponse parseIndexingResponse(
            JsonNode response,
            UUID expectedOwnerId,
            UUID expectedObjectId,
            UUID expectedAiJobId,
            UUID expectedVersionId,
            int expectedAttemptNumber,
            String expectedFilename,
            String expectedChecksum,
            long expectedBytes,
            String expectedSourceType
    ) {

        if (response == null) {
            throw invalidIndexingResponse(
                    "Python RAG returned an empty response."
            );
        }

        UUID ownerId = requiredIndexingUuid(response, "owner_id");
        UUID objectId = requiredIndexingUuid(response, "object_id");
        UUID aiJobId = requiredIndexingUuid(response, "ai_job_id");

        UUID indexVersionId =
                requiredIndexingUuid(response, "index_version_id");

        int attemptNumber =
                requiredIndexingPositiveInteger(response, "attempt_number");

        String filename =
                requiredIndexingText(response, "filename");

        String checksum =
                requiredIndexingText(response, "document_checksum");

        int chunksIndexed =
                requiredIndexingPositiveInteger(response, "chunks_indexed");

        long bytesIndexed =
                requiredIndexingPositiveLong(response, "bytes_indexed");

        String sourceType =
                requiredIndexingText(response, "source_type");

        String status =
                requiredIndexingText(response, "status");

        if (!expectedOwnerId.equals(ownerId)
                || !expectedObjectId.equals(objectId)
                || !expectedAiJobId.equals(aiJobId)
                || !expectedVersionId.equals(indexVersionId)
                || expectedAttemptNumber != attemptNumber) {

            throw invalidIndexingResponse(
                    "Returned identifiers or attempt do not match the request."
            );
        }

        if (!expectedFilename.equals(filename)) {
            throw invalidIndexingResponse(
                    "Returned filename does not match the indexed object."
            );
        }

        if (!expectedChecksum.equalsIgnoreCase(checksum)) {
            throw invalidIndexingResponse(
                    "Returned checksum does not match the indexed object."
            );
        }

        if (bytesIndexed != expectedBytes) {
            throw invalidIndexingResponse(
                    "Returned indexed byte count does not match the submitted content."
            );
        }

        if (!expectedSourceType.equals(sourceType)) {
            throw invalidIndexingResponse(
                    "Unexpected indexing source type."
            );
        }

        if (!"COMPLETED".equals(status)) {
            throw invalidIndexingResponse(
                    "Python RAG did not report completed indexing."
            );
        }

        return new RagIndexingResponse(
                ownerId,
                objectId,
                aiJobId,
                indexVersionId,
                attemptNumber,
                filename,
                checksum,
                chunksIndexed,
                bytesIndexed,
                sourceType,
                status
        );
    }

    private UUID requiredIndexingUuid(
            JsonNode node,
            String field
    ) {

        String value = requiredIndexingText(node, field);

        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException exception) {
            throw invalidIndexingResponse(
                    "Invalid UUID in field " + field + "."
            );
        }
    }

    private String requiredIndexingText(
            JsonNode node,
            String field
    ) {

        JsonNode value = node.path(field);

        if (!value.isTextual() || value.asText().isBlank()) {
            throw invalidIndexingResponse(
                    "Missing or invalid text field " + field + "."
            );
        }

        return value.asText();
    }

    private int requiredIndexingPositiveInteger(
            JsonNode node,
            String field
    ) {

        JsonNode value = node.path(field);

        if (!value.isIntegralNumber()
                || !value.canConvertToInt()
                || value.asInt() < 1) {

            throw invalidIndexingResponse(
                    "Invalid positive integer field " + field + "."
            );
        }

        return value.asInt();
    }

    private long requiredIndexingPositiveLong(
            JsonNode node,
            String field
    ) {

        JsonNode value = node.path(field);

        if (!value.isIntegralNumber()
                || !value.canConvertToLong()
                || value.asLong() < 1) {

            throw invalidIndexingResponse(
                    "Invalid positive long field " + field + "."
            );
        }

        return value.asLong();
    }

    private IllegalStateException invalidIndexingResponse(
            String message
    ) {

        return new IllegalStateException(
                "Python RAG returned an invalid indexing response: "
                        + message
        );
    }

    /**
     * Reconcile an uncertain AI provider usage reservation through Python RAG.
     *
     * The Python service verifies the reservation in Redis and performs
     * the token-balance adjustment atomically.
     */
    public String reconcileAiUsageReservation(
            UUID reservationId,
            UUID idempotencyKey,
            long actualInputTokens,
            long actualOutputTokens,
            String providerRequestId
    ) {

        if (!isConfigured()) {
            throw new IllegalStateException(
                    "STOREAPP_RAG_SHARED_TOKEN is not configured."
            );
        }

        Objects.requireNonNull(
                reservationId,
                "Reservation ID is required."
        );

        Objects.requireNonNull(
                idempotencyKey,
                "Reservation idempotency key is required."
        );

        if (actualInputTokens < 0
                || actualOutputTokens < 0
                || (actualInputTokens == 0 && actualOutputTokens == 0)) {

            throw new IllegalArgumentException(
                    "Actual token usage must be non-negative and non-zero."
            );
        }

        if (providerRequestId != null
                && providerRequestId.length() > 255) {

            throw new IllegalArgumentException(
                    "Provider request ID cannot exceed 255 characters."
            );
        }

        Map<String, Object> requestBody = new LinkedHashMap<>();

        requestBody.put(
                "idempotency_key",
                idempotencyKey.toString()
        );

        requestBody.put("actual_input_tokens", actualInputTokens);
        requestBody.put("actual_output_tokens", actualOutputTokens);

        if (providerRequestId != null && !providerRequestId.isBlank()) {
            requestBody.put("provider_request_id", providerRequestId);
        }

        try {

            JsonNode response = restClient.post()
                    .uri(
                            "/api/v1/internal/ai-usage/reservations/{reservationId}/settle",
                            reservationId
                    )
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(
                            "Authorization",
                            "Bearer " + sharedToken
                    )
                    .body(requestBody)
                    .retrieve()
                    .body(JsonNode.class);

            if (response == null
                    || !reservationId.toString().equals(
                            response.path("reservation_id").asText()
                    )) {

                throw new IllegalStateException(
                        "Python RAG returned an invalid reconciliation response."
                );
            }

            String status = response.path("status").asText();

            if (!"SETTLED".equals(status)
                    && !"ALREADY_SETTLED".equals(status)) {

                throw new IllegalStateException(
                        "Python RAG returned an unexpected reconciliation status."
                );
            }

            return status;

        } catch (RestClientException exception) {

            throw new IllegalStateException(
                    "Unable to reconcile AI usage through Python RAG.",
                    exception
            );
        }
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
            List<RagPublishedVersion> publishedVersions,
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
        Objects.requireNonNull(
                publishedVersions,
                "Published versions are required."
        );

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

        List<RagPublishedVersion> versions =
                normalizePublishedVersions(publishedVersions);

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
                "published_versions",
                versions.stream()
                        .map(version -> Map.<String, Object>of(
                                "index_version_id",
                                version.indexVersionId().toString(),
                                "attempt_number",
                                version.attemptNumber()
                        ))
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



    /**
     * Generates a document-grounded answer using Python RAG.
     *
     * Only PostgreSQL-authorized published versions are supplied.
     * Returned citations are checked against those exact versions
     * and the requested object selection.
     */
    public RagAnswerResponse answer(
            UUID ownerId,
            String query,
            List<RagPublishedVersion> publishedVersions,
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
        Objects.requireNonNull(
                publishedVersions,
                "Published versions are required."
        );

        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException(
                    "Question cannot be empty."
            );
        }

        if (topK < 1 || topK > 100) {
            throw new IllegalArgumentException(
                    "topK must be between 1 and 100."
            );
        }

        if (objectIds != null && objectIds.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException(
                    "Object IDs cannot contain null values."
            );
        }

        if (sourceType != null
                && !sourceType.equals("document")
                && !sourceType.equals("image")) {

            throw new IllegalArgumentException(
                    "Invalid answer source type."
            );
        }

        List<RagPublishedVersion> versions =
                normalizePublishedVersions(publishedVersions);

        List<UUID> objects = objectIds == null
                ? null
                : List.copyOf(new LinkedHashSet<>(objectIds));

        Map<String, Object> requestBody = new LinkedHashMap<>();

        requestBody.put("query", query.trim());
        requestBody.put("owner_id", ownerId.toString());

        requestBody.put(
                "published_versions",
                versions.stream()
                        .map(version -> Map.<String, Object>of(
                                "index_version_id",
                                version.indexVersionId().toString(),
                                "attempt_number",
                                version.attemptNumber()
                        ))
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

            JsonNode response = answerRestClient.post()
                    .uri("/api/v1/rag/answer")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(
                            "Authorization",
                            "Bearer " + sharedToken
                    )
                    .body(requestBody)
                    .retrieve()
                    .body(JsonNode.class);

            return parseAnswerResponse(
                    response,
                    versions,
                    objects,
                    topK
            );

        } catch (RestClientException exception) {

            throw new IllegalStateException(
                    "Unable to generate a document-grounded answer from Python RAG.",
                    exception
            );
        }
    }

    private List<RagPublishedVersion> normalizePublishedVersions(
            List<RagPublishedVersion> publishedVersions
    ) {

        Map<UUID, Integer> attemptsByVersion = new LinkedHashMap<>();

        for (RagPublishedVersion publishedVersion : publishedVersions) {

            Objects.requireNonNull(
                    publishedVersion,
                    "Published version cannot be null."
            );

            Integer previousAttempt = attemptsByVersion.putIfAbsent(
                    publishedVersion.indexVersionId(),
                    publishedVersion.attemptNumber()
            );

            if (previousAttempt != null
                    && previousAttempt != publishedVersion.attemptNumber()) {

                throw new IllegalArgumentException(
                        "Conflicting attempts supplied for one index version."
                );
            }
        }

        return attemptsByVersion.entrySet()
                .stream()
                .map(entry -> new RagPublishedVersion(
                        entry.getKey(),
                        entry.getValue()
                ))
                .toList();
    }

    private RagRetrievalResponse parseRetrievalResponse(
            JsonNode response,
            UUID expectedOwnerId,
            List<RagPublishedVersion> expectedPublishedVersions,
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

        Set<RagPublishedVersion> allowedVersions = Set.copyOf(expectedPublishedVersions);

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
            int attemptNumber = requiredPositiveInteger(
                    result,
                    "attempt_number"
            );

            if (!expectedOwnerId.equals(ownerId)) {
                throw invalidRetrievalResponse(
                        "A result belongs to another owner."
                );
            }

            RagPublishedVersion returnedPair =
                    new RagPublishedVersion(versionId, attemptNumber);

            if (!allowedVersions.contains(returnedPair)) {
                throw invalidRetrievalResponse(
                        "A result belongs to an unpublished or unrequested "
                                + "version/attempt pair."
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
                            attemptNumber,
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

    /**
     * Validates the answer and every returned source.
     *
     * A source must belong to an authorized published version
     * and, when supplied, one of the requested objects.
     */
    private RagAnswerResponse parseAnswerResponse(
            JsonNode response,
            List<RagPublishedVersion> expectedVersions,
            List<UUID> expectedObjects,
            int topK
    ) {

        if (response == null
                || !response.path("answer").isTextual()
                || !response.path("has_sufficient_evidence").isBoolean()
                || !response.path("sources").isArray()
                || !response.path("retrieval_cache_hit").isBoolean()) {

            throw invalidAnswerResponse(
                    "Missing or invalid answer response fields."
            );
        }

        String answer = response.path("answer").asText();

        if (answer.isBlank()) {
            throw invalidAnswerResponse(
                    "Answer cannot be empty."
            );
        }

        boolean sufficientEvidence =
                response.path("has_sufficient_evidence").asBoolean();

        JsonNode sourceNodes = response.path("sources");

        if (sourceNodes.size() > topK) {
            throw invalidAnswerResponse(
                    "Python RAG returned more sources than requested."
            );
        }

        Set<RagPublishedVersion> allowedVersions =
                Set.copyOf(expectedVersions);

        Set<UUID> allowedObjects = expectedObjects == null
                ? null
                : Set.copyOf(expectedObjects);

        List<RagAnswerSource> sources = new ArrayList<>();

        Set<String> sourceIds = new LinkedHashSet<>();

        for (JsonNode source : sourceNodes) {

            String sourceId = answerRequiredText(source, "source_id");

            // Python currently assigns identifiers such as S1, S2, S3.
            if (!sourceId.matches("S[1-9][0-9]*")) {
                throw invalidAnswerResponse(
                        "A source has an invalid source identifier."
                );
            }

            if (!sourceIds.add(sourceId)) {
                throw invalidAnswerResponse(
                        "Python RAG returned a duplicate source identifier."
                );
            }

            UUID objectId = answerRequiredUuid(source, "object_id");

            UUID versionId = answerRequiredUuid(
                    source,
                    "index_version_id"
            );

            int attemptNumber = answerRequiredPositiveInteger(
                    source,
                    "attempt_number"
            );

            RagPublishedVersion returnedVersion =
                    new RagPublishedVersion(versionId, attemptNumber);

            if (!allowedVersions.contains(returnedVersion)) {
                throw invalidAnswerResponse(
                        "A source belongs to an unpublished or unrequested "
                                + "version/attempt pair."
                );
            }

            if (allowedObjects != null
                    && !allowedObjects.contains(objectId)) {

                throw invalidAnswerResponse(
                        "A source belongs to an unrequested object."
                );
            }

            String filename = answerRequiredText(source, "filename");

            String excerpt = answerRequiredText(source, "excerpt");

            Integer chunkIndex = answerOptionalInteger(
                    source,
                    "chunk_index"
            );

            if (chunkIndex != null && chunkIndex < 0) {
                throw invalidAnswerResponse(
                        "A source has a negative chunk index."
                );
            }

            List<JsonNode> locations =
                    parseAnswerSourceLocations(source);

            sources.add(
                    new RagAnswerSource(
                            sourceId,
                            objectId,
                            versionId,
                            attemptNumber,
                            filename,
                            chunkIndex,
                            excerpt,
                            locations
                    )
            );
        }

        // Check that every inline citation references a returned source.
        Pattern citationPattern = Pattern.compile("\\[(S[1-9][0-9]*)\\]");

        Matcher matcher = citationPattern.matcher(answer);

        Set<String> citedIds = new LinkedHashSet<>();

        while (matcher.find()) {
            citedIds.add(matcher.group(1));
        }

        if (!sourceIds.containsAll(citedIds)) {
            throw invalidAnswerResponse(
                    "The answer references a source that was not returned."
            );
        }

        if (sufficientEvidence && citedIds.isEmpty()) {
            throw invalidAnswerResponse(
                    "An answer claiming sufficient evidence must contain citations."
            );
        }

        return new RagAnswerResponse(
                answer,
                sufficientEvidence,
                sources,
                response.path("retrieval_cache_hit").asBoolean()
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

    private int requiredPositiveInteger(
            JsonNode node,
            String field
    ) {

        JsonNode value = node.path(field);

        if (!value.isIntegralNumber()
                || !value.canConvertToInt()
                || value.asInt() < 1) {

            throw invalidRetrievalResponse(
                    "Missing or invalid positive integer field " + field + "."
            );
        }

        return value.asInt();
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

    private String answerRequiredText(
            JsonNode node,
            String field
    ) {

        JsonNode value = node.path(field);

        if (!value.isTextual()) {
            throw invalidAnswerResponse(
                    "Missing or invalid field " + field + "."
            );
        }

        return value.asText();
    }

    private UUID answerRequiredUuid(
            JsonNode node,
            String field
    ) {

        String value = answerRequiredText(node, field);

        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException exception) {
            throw invalidAnswerResponse(
                    "Invalid UUID in field " + field + "."
            );
        }
    }

    private int answerRequiredPositiveInteger(
            JsonNode node,
            String field
    ) {

        JsonNode value = node.path(field);

        if (!value.isIntegralNumber()
                || !value.canConvertToInt()
                || value.asInt() < 1) {

            throw invalidAnswerResponse(
                    "Invalid positive integer field " + field + "."
            );
        }

        return value.asInt();
    }

    private Integer answerOptionalInteger(
            JsonNode node,
            String field
    ) {

        JsonNode value = node.path(field);

        if (value.isMissingNode() || value.isNull()) {
            return null;
        }

        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw invalidAnswerResponse(
                    "Invalid integer field " + field + "."
            );
        }

        return value.asInt();
    }

    private List<JsonNode> parseAnswerSourceLocations(JsonNode source) {

        JsonNode locations = source.path("source_locations");

        if (locations.isMissingNode() || locations.isNull()) {
            return List.of();
        }

        if (!locations.isArray()) {
            throw invalidAnswerResponse(
                    "Invalid source_locations."
            );
        }

        List<JsonNode> parsed = new ArrayList<>();

        for (JsonNode location : locations) {
            parsed.add(location.deepCopy());
        }

        return List.copyOf(parsed);
    }

    private IllegalStateException invalidAnswerResponse(String message) {

        return new IllegalStateException(
                "Python RAG returned an invalid answer response: " + message
        );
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