package com.stranger.application.ai.rag.service;

import java.util.UUID;

/**
 * Immutable snapshot of a claimed Qdrant cleanup task.
 *
 * This contains everything required to call Python without
 * keeping a database transaction open.
 */
public record QdrantCleanupTask(
        UUID indexVersionId,
        UUID ownerId,
        UUID objectId,
        String sourceType,
        UUID leaseToken,
        int attemptCount
) {
}