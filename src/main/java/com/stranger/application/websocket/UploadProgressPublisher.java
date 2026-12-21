package com.stranger.application.websocket;

import com.stranger.application.websocket.dto.UploadProgressEvent;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;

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
}