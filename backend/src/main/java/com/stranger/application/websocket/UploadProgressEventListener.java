package com.stranger.application.websocket;

import com.stranger.application.websocket.dto.UploadProgressEvent;
import com.stranger.application.websocket.event.UploadProgressApplicationEvent;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Component;

import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.event.TransactionPhase;

import java.time.Instant;

@Component
@RequiredArgsConstructor
public class UploadProgressEventListener {

    private final RedisUploadProgressPublisher redisPublisher;

    // Process the event only after the database transaction commits.
    @TransactionalEventListener(
            phase = TransactionPhase.AFTER_COMMIT
    )
    public void handleUploadProgress(
            UploadProgressApplicationEvent applicationEvent
    ) {

        // Convert the internal Spring event into the WebSocket event DTO.
        UploadProgressEvent event = new UploadProgressEvent(
                applicationEvent.uploadId(),
                applicationEvent.eventType(),
                applicationEvent.partNumber(),
                applicationEvent.completedParts(),
                applicationEvent.totalParts(),
                applicationEvent.successfulReplicas(),
                applicationEvent.requiredReplicas(),
                applicationEvent.message(),
                Instant.now()
        );

        // Publish the committed event to all coordinator instances.
        redisPublisher.publish(event);
    }
}