package com.stranger.application.websocket;

import com.stranger.application.websocket.dto.UploadProgressEvent;
import com.stranger.application.websocket.dto.UploadProgressEventType;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class UploadProgressPublisher {

    private static final Logger log =
            LoggerFactory.getLogger(UploadProgressPublisher.class);

    private final SimpMessagingTemplate messagingTemplate;

    public void publish(
            UUID uploadId,
            UploadProgressEventType eventType,
            Integer partNumber,
            Integer completedParts,
            Integer totalParts,
            Integer successfulReplicas,
            Integer requiredReplicas,
            String message
    ) {

        // Construct the progress event with its current timestamp.
        UploadProgressEvent event = new UploadProgressEvent(
                uploadId,
                eventType,
                partNumber,
                completedParts,
                totalParts,
                successfulReplicas,
                requiredReplicas,
                message,
                Instant.now()
        );

        // Each upload has its own WebSocket destination.
        String destination = "/topic/uploads/" + uploadId;

        try {

            // Send the event to all clients subscribed to this upload.
            messagingTemplate.convertAndSend(destination, event);

        } catch (RuntimeException exception) {

            // A notification failure must not interrupt file storage.
            // HTTP/database operations remain the source of truth.
            log.warn(
                    "Unable to publish progress for upload {}",
                    uploadId,
                    exception
            );
        }
    }
}
