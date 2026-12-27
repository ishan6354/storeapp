package com.stranger.application.ai.rag.client;

import java.util.List;
import java.util.Objects;

public record RagAnswerResponse(
        String answer,
        boolean hasSufficientEvidence,
        List<RagAnswerSource> sources,
        boolean retrievalCacheHit
) {
    public RagAnswerResponse {
        Objects.requireNonNull(answer, "Answer is required.");

        if (answer.isBlank()) {
            throw new IllegalArgumentException("Answer cannot be empty.");
        }

        sources = sources == null
                ? List.of()
                : List.copyOf(sources);
    }
}