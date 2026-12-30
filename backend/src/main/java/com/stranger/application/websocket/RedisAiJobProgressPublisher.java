package com.stranger.application.websocket;

import com.stranger.application.websocket.dto.AiJobProgressEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
@RequiredArgsConstructor
@Slf4j
public class RedisAiJobProgressPublisher {

    // Redis channel dedicated to AI job progress notifications.
    public static final String CHANNEL = "storeapp:ai-job-progress";

    private final StringRedisTemplate redisTemplate;
    private final JsonMapper jsonMapper;

    // Serializes an event and publishes it to Redis.
    public void publish(AiJobProgressEvent event) {

        try {
            // Convert the Java event object into JSON.
            String payload = jsonMapper.writeValueAsString(event);

            // Publish the JSON message to the AI progress channel.
            redisTemplate.convertAndSend(CHANNEL, payload);

        } catch (Exception exception) {

            // Redis notification failure must not interrupt AI job processing.
            log.warn(
                    "Failed to publish AI job progress event for job {}",
                    event.jobId(),
                    exception
            );
        }
    }
}