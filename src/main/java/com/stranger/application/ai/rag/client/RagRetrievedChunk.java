package com.stranger.application.ai.rag.client;

import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.UUID;

public record RagRetrievedChunk(
        UUID id,
        double score,
        UUID ownerId,
        UUID objectId,
        UUID indexVersionId,
        int attemptNumber,
        String documentChecksum,
        String sourceType,
        String filename,
        Integer chunkIndex,
        String text,
        List<JsonNode> sourceLocations
) {
    public RagRetrievedChunk {
        sourceLocations = sourceLocations == null
                ? List.of()
                : List.copyOf(sourceLocations);
    }
}