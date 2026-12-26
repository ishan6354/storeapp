package com.stranger.application.ai.rag.client;

import java.util.List;

public record RagRetrievalResponse(
        List<RagRetrievedChunk> results,
        boolean cacheHit
) {
    public RagRetrievalResponse {
        results = results == null
                ? List.of()
                : List.copyOf(results);
    }
}