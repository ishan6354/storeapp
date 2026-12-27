package com.stranger.application.ai.rag.client;

import java.util.Objects;
import java.util.UUID;

/**
 * Identifies one exact published indexing attempt.
 */
public record RagPublishedVersion(
        UUID indexVersionId,
        int attemptNumber
) {
    public RagPublishedVersion {
        Objects.requireNonNull(
                indexVersionId,
                "Index version ID is required."
        );

        if (attemptNumber < 1) {
            throw new IllegalArgumentException(
                    "Published attempt number must be positive."
            );
        }
    }
}
