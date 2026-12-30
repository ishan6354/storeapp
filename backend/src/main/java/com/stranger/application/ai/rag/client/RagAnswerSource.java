package com.stranger.application.ai.rag.client;

import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

public record RagAnswerSource(
        String sourceId,
        UUID objectId,
        UUID indexVersionId,
        int attemptNumber,
        String filename,
        Integer chunkIndex,
        String excerpt,
        List<JsonNode> sourceLocations
) {
    public RagAnswerSource {
        Objects.requireNonNull(sourceId, "Source ID is required.");
        Objects.requireNonNull(objectId, "Object ID is required.");
        Objects.requireNonNull(indexVersionId, "Index version ID is required.");
        Objects.requireNonNull(filename, "Filename is required.");
        Objects.requireNonNull(excerpt, "Source excerpt is required.");

        if (sourceId.isBlank()) {
            throw new IllegalArgumentException("Source ID cannot be empty.");
        }

        if (attemptNumber < 1) {
            throw new IllegalArgumentException("Attempt number must be positive.");
        }

        if (chunkIndex != null && chunkIndex < 0) {
            throw new IllegalArgumentException("Chunk index cannot be negative.");
        }

        sourceLocations = sourceLocations == null
                ? List.of()
                : List.copyOf(sourceLocations);
    }
}