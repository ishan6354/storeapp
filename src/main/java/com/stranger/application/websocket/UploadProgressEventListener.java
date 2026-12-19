package com.stranger.application.websocket;

import com.stranger.application.websocket.event.UploadProgressApplicationEvent;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.event.TransactionPhase;

@Component
@RequiredArgsConstructor
public class UploadProgressEventListener {

    private final UploadProgressPublisher progressPublisher;

    // This listener runs only after the publishing transaction commits.
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleUploadProgress(
            UploadProgressApplicationEvent event
    ) {

        // Forward the committed event to the WebSocket publisher.
        progressPublisher.publish(
                event.uploadId(),
                event.eventType(),
                event.partNumber(),
                event.completedParts(),
                event.totalParts(),
                event.successfulReplicas(),
                event.requiredReplicas(),
                event.message()
        );
    }
}
