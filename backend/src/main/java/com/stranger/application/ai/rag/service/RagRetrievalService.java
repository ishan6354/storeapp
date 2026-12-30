package com.stranger.application.ai.rag.service;

import com.stranger.application.ai.rag.client.RagAnswerResponse;
import com.stranger.application.ai.rag.client.RagClient;
import com.stranger.application.ai.rag.client.RagRetrievalResponse;
import com.stranger.application.ai.rag.client.RagPublishedVersion;

import com.stranger.application.ai.rag.domain.DocumentIndexStatus;
import com.stranger.application.ai.rag.domain.DocumentIndexVersion;
import com.stranger.application.ai.rag.domain.DocumentSourceType;

import com.stranger.application.ai.rag.repository.DocumentIndexVersionRepository;

import com.stranger.application.domain.ObjectStatus;
import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Coordinates owner-scoped document retrieval.
 *
 * PostgreSQL determines which indexing versions are published.
 * Python RAG never receives version IDs supplied directly
 * by an untrusted caller.
 */
@Service
@RequiredArgsConstructor
public class RagRetrievalService {

    private final DocumentIndexVersionRepository indexVersionRepository;

    private final RagClient ragClient;

    public RagRetrievalResponse retrieve(
            UUID ownerId,
            String query,
            List<UUID> objectIds,
            int topK,
            DocumentSourceType sourceType
    ) {

        // --------------------------------------------------------
        // STEP 1: VALIDATE REQUEST
        // --------------------------------------------------------

        if (ownerId == null) {
            throw new IllegalArgumentException(
                    "Owner ID is required."
            );
        }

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

        if (objectIds != null && objectIds.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException(
                    "Object IDs cannot contain null values."
            );
        }

        // Preserve insertion order while removing duplicates.
        List<UUID> selectedObjectIds = objectIds == null
                ? null
                : List.copyOf(
                        new LinkedHashSet<>(objectIds)
                );

        // An explicit empty selection must never mean all objects.
        if (selectedObjectIds != null
                && selectedObjectIds.isEmpty()) {

            return emptyResponse();
        }

        // --------------------------------------------------------
        // STEP 2: RESOLVE PUBLISHED VERSIONS FROM POSTGRESQL
        // --------------------------------------------------------

        List<DocumentIndexVersion> publishedVersions =
                findPublishedVersions(
                        ownerId,
                        selectedObjectIds,
                        sourceType
                );

        // --------------------------------------------------------
        // STEP 3: EXTRACT TRUSTED VERSION IDS
        // --------------------------------------------------------

        List<RagPublishedVersion> publishedPairs =
                publishedVersions.stream()
                        .map(version -> {
                            Objects.requireNonNull(
                                    version,
                                    "Published version cannot be null."
                            );

                            Integer attemptNumber =
                                    version.getPublishedAttemptNumber();

                            if (attemptNumber == null || attemptNumber < 1) {
                                throw new IllegalStateException(
                                        "Published version has no valid "
                                                + "published attempt number."
                                );
                            }

                            return new RagPublishedVersion(
                                    Objects.requireNonNull(
                                            version.getId(),
                                            "Published version ID is required."
                                    ),
                                    attemptNumber
                            );
                        })
                        .distinct()
                        .toList();

        // Nothing searchable means no Python request is necessary.
        if (publishedPairs.isEmpty()) {
            return emptyResponse();
        }

        // --------------------------------------------------------
        // STEP 4: CALL PYTHON RAG
        // --------------------------------------------------------

        return ragClient.retrieve(
                ownerId,
                query.trim(),
                publishedPairs,
                selectedObjectIds,
                topK,
                sourceType == null
                        ? null
                        : sourceType.toExternalValue()
        );
    }

    /**
     * Generates an answer using the owner's published documents.
     *
     * Published versions are resolved from PostgreSQL rather than
     * accepted directly from the caller.
     *
     * The same authorization rules used by retrieval apply here.
     */
    public RagAnswerResponse answer(
            UUID ownerId,
            String question,
            List<UUID> objectIds,
            int topK,
            DocumentSourceType sourceType
    ) {

        if (ownerId == null) {
            throw new IllegalArgumentException(
                    "Owner ID is required."
            );
        }

        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException(
                    "Question cannot be empty."
            );
        }

        if (question.length() > 8000) {
            throw new IllegalArgumentException(
                    "Question cannot exceed 8000 characters."
            );
        }

        if (topK < 1 || topK > 100) {
            throw new IllegalArgumentException(
                    "topK must be between 1 and 100."
            );
        }

        if (objectIds != null
                && objectIds.stream().anyMatch(Objects::isNull)) {

            throw new IllegalArgumentException(
                    "Object IDs cannot contain null values."
            );
        }

        List<UUID> selectedObjectIds = objectIds == null
                ? null
                : List.copyOf(new LinkedHashSet<>(objectIds));

        // An explicitly empty selection must not become unrestricted.
        if (selectedObjectIds != null
                && selectedObjectIds.isEmpty()) {

            return ragClient.answer(
                    ownerId,
                    question.trim(),
                    List.of(),
                    selectedObjectIds,
                    topK,
                    sourceType == null
                            ? null
                            : sourceType.toExternalValue()
            );
        }

        List<RagPublishedVersion> publishedPairs =
                resolvePublishedPairs(
                        ownerId,
                        selectedObjectIds,
                        sourceType
                );

        // An empty published-version list is safe: Python returns
        // an insufficient-evidence response without unrestricted retrieval.
        return ragClient.answer(
                ownerId,
                question.trim(),
                publishedPairs,
                selectedObjectIds,
                topK,
                sourceType == null
                        ? null
                        : sourceType.toExternalValue()
        );
    }

    /**
     * Resolves exact published version/attempt pairs from PostgreSQL.
     *
     * Both retrieval and answer generation must use this method.
     */
    private List<RagPublishedVersion> resolvePublishedPairs(
            UUID ownerId,
            List<UUID> selectedObjectIds,
            DocumentSourceType sourceType
    ) {

        List<DocumentIndexVersion> publishedVersions =
                findPublishedVersions(
                        ownerId,
                        selectedObjectIds,
                        sourceType
                );

        return publishedVersions.stream()
                .map(version -> {

                    Objects.requireNonNull(
                            version,
                            "Published version cannot be null."
                    );

                    Integer attemptNumber =
                            version.getPublishedAttemptNumber();

                    if (attemptNumber == null || attemptNumber < 1) {
                        throw new IllegalStateException(
                                "Published version has no valid "
                                        + "published attempt number."
                        );
                    }

                    return new RagPublishedVersion(
                            Objects.requireNonNull(
                                    version.getId(),
                                    "Published version ID is required."
                            ),
                            attemptNumber
                    );
                })
                .distinct()
                .toList();
    }

    private List<DocumentIndexVersion> findPublishedVersions(
            UUID ownerId,
            List<UUID> objectIds,
            DocumentSourceType sourceType
    ) {

        DocumentIndexStatus published =
                DocumentIndexStatus.PUBLISHED;

        ObjectStatus active = ObjectStatus.ACTIVE;

        if (objectIds != null && sourceType != null) {

            return indexVersionRepository
                    .findAllPublishedForActiveObjectsByObjectIdsAndSourceType(
                            ownerId,
                            objectIds,
                            sourceType,
                            published,
                            active
                    );
        }

        if (objectIds != null) {

            return indexVersionRepository
                    .findAllPublishedForActiveObjectsByObjectIds(
                            ownerId,
                            objectIds,
                            published,
                            active
                    );
        }

        if (sourceType != null) {

            return indexVersionRepository
                    .findAllPublishedForActiveObjectsBySourceType(
                            ownerId,
                            sourceType,
                            published,
                            active
                    );
        }

        return indexVersionRepository
                .findAllPublishedForActiveObjects(
                        ownerId,
                        published,
                        active
                );
    }

    private RagRetrievalResponse emptyResponse() {

        return new RagRetrievalResponse(
                List.of(),
                false
        );
    }
}