package com.stranger.application.websocket.dto;

import java.time.Instant;
import java.util.UUID;

// Represents one real-time upload progress notification.
public record UploadProgressEvent(

        UUID uploadId,

        UploadProgressEventType eventType,

        Integer partNumber,

        Integer completedParts,

        Integer totalParts,

        Integer successfulReplicas,

        Integer requiredReplicas,

        String message,

        Instant timestamp

) {
}
