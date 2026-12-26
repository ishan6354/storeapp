package com.stranger.application.websocket.dto;

// Describes the lifecycle transition represented by an AI job event.
public enum AiJobProgressEventType {

    JOB_QUEUED,

    PROCESSING_STARTED,

    PROGRESS_UPDATED,

    JOB_COMPLETED,

    JOB_FAILED,

    JOB_CANCELLATION_REQUESTED,

    JOB_CANCELLED,

    RETRY_SCHEDULED
}