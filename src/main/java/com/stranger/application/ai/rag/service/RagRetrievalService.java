package com.stranger.application.ai.rag.service;

import com.stranger.application.ai.rag.client.RagClient;
import com.stranger.application.ai.rag.client.RagRetrievalResponse;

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

        List<UUID> publishedVersionIds = publishedVersions.stream()
                .map(DocumentIndexVersion::getId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();

        // Nothing searchable means no Python request is necessary.
        if (publishedVersionIds.isEmpty()) {
            return emptyResponse();
        }

        // --------------------------------------------------------
        // STEP 4: CALL PYTHON RAG
        // --------------------------------------------------------

        return ragClient.retrieve(
                ownerId,
                query.trim(),
                publishedVersionIds,
                selectedObjectIds,
                topK,
                sourceType == null
                        ? null
                        : sourceType.toExternalValue()
        );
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