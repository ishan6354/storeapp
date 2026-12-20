package com.stranger.application.websocket;

import lombok.RequiredArgsConstructor;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import org.springframework.data.redis.connection.RedisConnectionFactory;

import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

@Configuration
@RequiredArgsConstructor
public class RedisUploadProgressConfig {

    // Create the Redis channel used for upload-progress events.
    @Bean
    public ChannelTopic uploadProgressTopic() {

        return new ChannelTopic(
                RedisUploadProgressPublisher.CHANNEL
        );
    }

    // Register the subscriber so it receives messages from Redis.
    @Bean
    public RedisMessageListenerContainer redisMessageListenerContainer(
            RedisConnectionFactory connectionFactory,
            RedisUploadProgressSubscriber subscriber,
            ChannelTopic uploadProgressTopic
    ) {

        RedisMessageListenerContainer container =
                new RedisMessageListenerContainer();

        // Connect the listener container to our configured Redis server.
        container.setConnectionFactory(connectionFactory);

        // Deliver messages from the upload-progress channel
        // to our subscriber.
        container.addMessageListener(
                subscriber,
                uploadProgressTopic
        );

        return container;
    }
}