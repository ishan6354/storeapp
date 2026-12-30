package com.stranger.application.websocket;

import com.stranger.application.websocket.dto.AiJobProgressEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
public class AiJobProgressPublisher {

    private final SimpMessagingTemplate messagingTemplate;

    // Sends an AI job event to clients subscribed to that particular job.
    public void publish(AiJobProgressEvent event) {

        // Each job has its own STOMP destination.
        String destination = "/topic/ai-jobs/" + event.jobId();

        try {
            messagingTemplate.convertAndSend(destination, event);
        } catch (RuntimeException exception) {

            // A notification failure must not crash the AI job processing flow.
            log.warn(
                    "Failed to publish AI job progress event for job {}",
                    event.jobId(),
                    exception
            );
        }
    }
}