package com.stranger.application.websocket;

import com.stranger.application.websocket.dto.AiJobProgressEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@RequiredArgsConstructor
@Slf4j
public class AiJobProgressEventListener {

    private final RedisAiJobProgressPublisher redisPublisher;

    // This method runs only after the transaction that published
    // the event has successfully committed.
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleAiJobProgressEvent(AiJobProgressEvent event) {

        log.debug(
                "Publishing AI job progress event: jobId={}, eventType={}",
                event.jobId(),
                event.eventType()
        );

        // Redis distributes the event to the application instances.
        redisPublisher.publish(event);
    }
}