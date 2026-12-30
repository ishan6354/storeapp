package com.stranger.application.websocket.event;

import com.stranger.application.websocket.dto.UploadProgressEventType;

import java.util.UUID;

// Internal Spring application event.
// This is not the JSON message sent directly to the frontend.
public record UploadProgressApplicationEvent(

        UUID uploadId,

        UploadProgressEventType eventType,

        Integer partNumber,

        Integer completedParts,

        Integer totalParts,

        Integer successfulReplicas,

        Integer requiredReplicas,

        String message

) {
}
