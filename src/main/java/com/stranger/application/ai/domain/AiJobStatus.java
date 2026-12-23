package com.stranger.application.ai.domain;

/**
 * Represents the lifecycle of an AI processing job.
 */
public enum AiJobStatus {

    // Waiting for a worker.
    QUEUED,

    // Currently being processed.
    RUNNING,

    // Successfully completed.
    COMPLETED,

    // Processing failed permanently.
    FAILED,

    // Cancelled by the user or system.
    CANCELLED
}