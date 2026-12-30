package com.stranger.application.ai.domain;

/**
 * Represents the lifecycle of an AI processing job.
 */
public enum AiJobStatus {

    // Waiting for a worker.
    QUEUED,

    // Currently being processed.
    RUNNING,

    // Cancellation requested; worker must stop and acknowledge.
    CANCELLING,

    // Successfully completed.
    COMPLETED,

    // Processing failed permanently.
    FAILED,

    // Cancellation acknowledged.
    CANCELLED
}