package com.stranger.application.ai.dto.response;

import java.util.UUID;

/**
 * Public representation of one matching original StoreApp image.
 *
 * Internal VLM descriptions, retrieved chunk text, embeddings,
 * and indexing-job information are deliberately excluded.
 */
public record ImageSearchResult(
        UUID objectId,
        String originalFilename,
        String contentType,
        long sizeBytes,
        double similarityScore,
        String downloadUrl
) {
}