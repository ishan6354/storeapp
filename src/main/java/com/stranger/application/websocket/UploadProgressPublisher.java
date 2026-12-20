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

    // Forward an already-created event to local WebSocket subscribers.
    public void publish(UploadProgressEvent event) {

        String destination = "/topic/uploads/" + event.uploadId();

        try {

            // Send the event to clients connected to this coordinator.
            messagingTemplate.convertAndSend(destination, event);

        } catch (RuntimeException exception) {

            // A WebSocket failure must not affect storage operations.
            log.warn(
                    "Unable to deliver WebSocket event for upload {}",
                    event.uploadId(),
                    exception
            );
        }
    }

    // Retain the earlier method signature for compatibility
    // with any existing callers.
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

        publish(event);
    }
}