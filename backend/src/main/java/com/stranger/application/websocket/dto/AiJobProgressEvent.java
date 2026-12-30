package com.stranger.application.websocket.dto;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;

import java.time.Instant;
import java.util.UUID;

// Represents a progress notification sent to clients subscribed to an AI job.
public record AiJobProgressEvent(

        UUID jobId,
        AiJobProgressEventType eventType,
        AiJobStatus status,
        int progressPercent,
        String message,
        Instant timestamp

) {

    // Creates an event using the current state of the AI job.
    public static AiJobProgressEvent from(
            AiJob job,
            AiJobProgressEventType eventType
    ) {
        return new AiJobProgressEvent(
                job.getId(),
                eventType,
                job.getStatus(),
                job.getProgressPercent(),
                job.getStatusMessage(),
                Instant.now()
        );
    }
}