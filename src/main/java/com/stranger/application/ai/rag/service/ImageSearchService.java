package com.stranger.application.ai.rag.service;

import com.stranger.application.ai.dto.response.ImageSearchResponse;
import com.stranger.application.ai.dto.response.ImageSearchResult;

import com.stranger.application.ai.rag.client.RagRetrievedChunk;
import com.stranger.application.ai.rag.client.RagRetrievalResponse;

import com.stranger.application.ai.rag.domain.DocumentSourceType;

import com.stranger.application.domain.ObjectStatus;
import com.stranger.application.domain.StoredObject;

import com.stranger.application.repository.StoredObjectRepository;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;


/**
 * Performs authenticated natural-language searches over stored images.
 *
 * Search pipeline:
 *
 * 1. Resolve published IMAGE index versions through PostgreSQL.
 * 2. Retrieve matching image-description chunks through Python RAG.
 * 3. Combine duplicate chunks belonging to the same object.
 * 4. Resolve original ACTIVE objects belonging to the authenticated owner.
 * 5. Return only original image metadata.
 *
 * SECURITY:
 *
 * The VLM-generated description is used internally by vector retrieval.
 * This service never copies retrieved chunk text into its response.
 *
 * The original image remains the object stored by StoreApp.
 */
@Service
@RequiredArgsConstructor
public class ImageSearchService {

    private static final int MAX_TOP_K = 100;

    /*
     * Retrieve additional chunks because multiple chunks can belong
     * to the same image. This improves the number of unique images
     * returned after deduplication.
     */
    private static final int RETRIEVAL_OVERFETCH_MULTIPLIER = 5;

    private final RagRetrievalService retrievalService;

    private final StoredObjectRepository objectRepository;


    // ============================================================
    // 1. SEARCH STORED IMAGES
    // ============================================================

    /**
     * Searches the authenticated owner's published image indexes.
     *
     * @param ownerId authenticated StoreApp user
     * @param query natural-language search query
     * @param topK maximum number of unique images to return
     * @return matching original image metadata
     */
    public ImageSearchResponse search(
            UUID ownerId,
            String query,
            int topK
    ) {

        // --------------------------------------------------------
        // STEP 1: VALIDATE THE REQUEST
        // --------------------------------------------------------

        if (ownerId == null) {

            throw new IllegalArgumentException(
                    "Authenticated owner ID is required."
            );
        }

        if (query == null || query.isBlank()) {

            throw new IllegalArgumentException(
                    "Image-search query cannot be empty."
            );
        }

        if (query.length() > 8000) {

            throw new IllegalArgumentException(
                    "Image-search query cannot exceed 8000 characters."
            );
        }

        if (topK < 1 || topK > MAX_TOP_K) {

            throw new IllegalArgumentException(
                    "Image-search topK must be between 1 and 100."
            );
        }

        String normalizedQuery = query.strip();

        // --------------------------------------------------------
        // STEP 2: RETRIEVE ONLY PUBLISHED IMAGE INDEXES
        // --------------------------------------------------------

        int retrievalLimit = Math.min(
                MAX_TOP_K,
                topK * RETRIEVAL_OVERFETCH_MULTIPLIER
        );

        RagRetrievalResponse retrievalResponse =
                retrievalService.retrieve(
                        ownerId,
                        normalizedQuery,
                        null,
                        retrievalLimit,
                        DocumentSourceType.IMAGE
                );

        if (retrievalResponse == null
                || retrievalResponse.results().isEmpty()) {

            return emptyResponse();
        }

        // --------------------------------------------------------
        // STEP 3: DEDUPLICATE MATCHING IMAGE OBJECTS
        // --------------------------------------------------------

        /*
         * One image can produce multiple indexed chunks.
         *
         * Keep the highest similarity score for each object.
         * LinkedHashMap preserves the order in which objects
         * were first encountered.
         */
        Map<UUID, Double> scoresByObjectId =
                new LinkedHashMap<>();

        for (RagRetrievedChunk chunk : retrievalResponse.results()) {

            if (chunk == null) {

                throw new IllegalStateException(
                        "Python RAG returned a null image-search result."
                );
            }

            // Defense-in-depth owner validation.
            if (!ownerId.equals(chunk.ownerId())) {

                throw new IllegalStateException(
                        "Image-search result belongs to another owner."
                );
            }

            // Only image results are permitted here.
            if (!"image".equals(chunk.sourceType())) {

                throw new IllegalStateException(
                        "Python RAG returned a non-image search result."
                );
            }

            if (chunk.objectId() == null) {

                throw new IllegalStateException(
                        "Image-search result has no object identifier."
                );
            }

            if (!Double.isFinite(chunk.score())) {

                throw new IllegalStateException(
                        "Image-search result has an invalid similarity score."
                );
            }

            scoresByObjectId.merge(
                    chunk.objectId(),
                    chunk.score(),
                    Math::max
            );
        }

        if (scoresByObjectId.isEmpty()) {
            return emptyResponse();
        }

        // --------------------------------------------------------
        // STEP 4: BATCH-RESOLVE ORIGINAL STOREAPP OBJECTS
        // --------------------------------------------------------

        List<UUID> objectIds =
                new ArrayList<>(scoresByObjectId.keySet());

        /*
         * PostgreSQL must independently confirm:
         *
         * - The object belongs to the authenticated owner.
         * - The object remains ACTIVE.
         *
         * Deleted, inaccessible, and inactive objects are not returned.
         */
        List<StoredObject> storedObjects =
                objectRepository.findAllByIdsAndOwnerIdAndStatus(
                        objectIds,
                        ownerId,
                        ObjectStatus.ACTIVE
                );

        if (storedObjects == null || storedObjects.isEmpty()) {
            return emptyResponse();
        }

        Map<UUID, StoredObject> objectsById =
                new LinkedHashMap<>();

        for (StoredObject object : storedObjects) {

            if (object == null || object.getId() == null) {
                continue;
            }

            // Defense-in-depth ownership and lifecycle validation.
            if (!ownerId.equals(object.getOwnerId())
                    || object.getStatus() != ObjectStatus.ACTIVE) {
                continue;
            }

            String contentType = object.getContentType();

            if (contentType == null
                    || !contentType.toLowerCase(
                            java.util.Locale.ROOT
                    ).startsWith("image/")) {
                continue;
            }

            if (object.getOriginalFilename() == null
                    || object.getOriginalFilename().isBlank()
                    || object.getSizeBytes() <= 0) {
                continue;
            }

            objectsById.putIfAbsent(
                    object.getId(),
                    object
            );
        }

        // --------------------------------------------------------
        // STEP 5: BUILD PUBLIC IMAGE RESULTS
        // --------------------------------------------------------

        /*
         * The final response is built exclusively from:
         *
         * - PostgreSQL object metadata.
         * - The vector similarity score.
         *
         * Retrieved chunk text and VLM descriptions are discarded.
         */
        List<ImageSearchResult> results =
                scoresByObjectId.entrySet()
                        .stream()

                        // Highest-scoring image first.
                        .sorted(
                                Map.Entry.<UUID, Double>comparingByValue(
                                        Comparator.reverseOrder()
                                )
                        )

                        // Resolve the original ACTIVE object.
                        .map(entry -> {

                            StoredObject object =
                                    objectsById.get(entry.getKey());

                            if (object == null) {
                                return null;
                            }

                            return new ImageSearchResult(
                                    object.getId(),
                                    object.getOriginalFilename(),
                                    object.getContentType(),
                                    object.getSizeBytes(),
                                    entry.getValue(),
                                    "/api/objects/" + object.getId()
                            );
                        })

                        // Exclude objects that are no longer eligible.
                        .filter(java.util.Objects::nonNull)

                        // Return only the requested number of unique images.
                        .limit(topK)

                        .toList();

        return new ImageSearchResponse(results);
    }


    // ============================================================
    // 2. EMPTY RESPONSE
    // ============================================================

    private ImageSearchResponse emptyResponse() {

        return new ImageSearchResponse(
                List.of()
        );
    }
}