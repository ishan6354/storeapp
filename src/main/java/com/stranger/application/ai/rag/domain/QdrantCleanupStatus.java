package com.stranger.application.ai.rag.domain;

/**
 * Tracks whether a document version requires Qdrant cleanup.
 */
public enum QdrantCleanupStatus {

    // This version has not been scheduled for cleanup.
    NOT_REQUIRED,

    // Cleanup is waiting to be processed.
    PENDING,

    // A cleanup worker currently owns the cleanup lease.
    IN_PROGRESS,

    // All vectors belonging to this version have been removed.
    COMPLETED
}