package com.stranger.application.websocket;

import com.stranger.application.websocket.dto.UploadProgressEvent;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class RedisUploadProgressPublisher {

    private static final Logger log =
            LoggerFactory.getLogger(RedisUploadProgressPublisher.class);

    // All coordinator instances publish to the same Redis channel.
    public static final String CHANNEL = "storeapp:upload-progress";

    private final StringRedisTemplate redisTemplate;

    // Spring Boot 4's configured Jackson 3 JSON mapper.
    private final JsonMapper jsonMapper;

    public void publish(UploadProgressEvent event) {

        try {

            // Convert the Java event into JSON.
            String message = jsonMapper.writeValueAsString(event);

            // Publish the JSON message to Redis.
            redisTemplate.convertAndSend(CHANNEL, message);

        } catch (Exception exception) {

            // A notification failure must never interrupt file storage.
            // The upload-status API remains the source of truth.
            log.warn(
                    "Unable to publish upload event to Redis for upload {}",
                    event.uploadId(),
                    exception
            );
        }
    }
}
