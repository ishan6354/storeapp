package com.stranger.application.websocket;

import com.stranger.application.websocket.dto.AiJobProgressEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

@Component
@RequiredArgsConstructor
@Slf4j
public class RedisAiJobProgressSubscriber implements MessageListener {

    private final JsonMapper jsonMapper;
    private final AiJobProgressPublisher progressPublisher;

    // Called automatically when Redis delivers a message on the subscribed channel.
    @Override
    public void onMessage(Message message, byte[] pattern) {

        try {
            // Redis supplies the message body as bytes, so decode it into JSON.
            String payload = new String(
                    message.getBody(),
                    StandardCharsets.UTF_8
            );

            // Convert the JSON message back into our Java event object.
            AiJobProgressEvent event = jsonMapper.readValue(
                    payload,
                    AiJobProgressEvent.class
            );

            // Forward the event to connected STOMP clients.
            progressPublisher.publish(event);

        } catch (Exception exception) {

            // Ignore malformed messages rather than disrupting the Redis listener.
            log.warn("Failed to process Redis AI job progress message", exception);
        }
    }
}