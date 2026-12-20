package com.stranger.application.websocket;

import com.stranger.application.websocket.dto.UploadProgressEvent;

import lombok.RequiredArgsConstructor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;

import org.springframework.stereotype.Service;

import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class RedisUploadProgressSubscriber implements MessageListener {

    private static final Logger log =
            LoggerFactory.getLogger(RedisUploadProgressSubscriber.class);

    private final JsonMapper jsonMapper;

    // This publisher forwards events to local STOMP WebSocket clients.
    private final UploadProgressPublisher uploadProgressPublisher;

    @Override
    public void onMessage(Message message, byte[] pattern) {

        try {

            // Retrieve the JSON payload received from Redis.
            byte[] messageBody = message.getBody();

            // Convert JSON back into our upload-progress event.
            UploadProgressEvent event = jsonMapper.readValue(
                    messageBody,
                    UploadProgressEvent.class
            );

            if (event == null) {
                log.warn("Received an empty upload-progress event.");
                return;
            }

            // Forward the event to WebSocket subscribers connected
            // to this particular coordinator.
            uploadProgressPublisher.publish(event);

        } catch (Exception exception) {

            // A malformed message must not terminate the listener.
            log.error(
                    "Unable to process Redis upload-progress message.",
                    exception
            );
        }
    }
}
