package com.stranger.application.ai.rag.client;

import java.util.UUID;

/**
 * Validated result returned by the Python RAG indexing endpoint.
 */
public record RagIndexingResponse(
        UUID ownerId,
        UUID objectId,
        UUID aiJobId,
        UUID indexVersionId,
        int attemptNumber,
        String filename,
        String documentChecksum,
        int chunksIndexed,
        long bytesIndexed,
        String sourceType,
        String status
) {
}
