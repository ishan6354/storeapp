package com.stranger.application.websocket;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

@Configuration
public class RedisUploadProgressConfig {

    // Existing Redis channel for distributed upload progress events.
    @Bean
    public ChannelTopic uploadProgressTopic() {
        return new ChannelTopic(RedisUploadProgressPublisher.CHANNEL);
    }

    // New Redis channel for distributed AI job progress events.
    @Bean
    public ChannelTopic aiJobProgressTopic() {
        return new ChannelTopic(RedisAiJobProgressPublisher.CHANNEL);
    }

    // A single listener container subscribes to both Redis channels.
    @Bean
    public RedisMessageListenerContainer redisMessageListenerContainer(
            RedisConnectionFactory connectionFactory,

            RedisUploadProgressSubscriber uploadProgressSubscriber,
            RedisAiJobProgressSubscriber aiJobProgressSubscriber,

            @Qualifier("uploadProgressTopic")
            ChannelTopic uploadProgressTopic,

            @Qualifier("aiJobProgressTopic")
            ChannelTopic aiJobProgressTopic
    ) {
        RedisMessageListenerContainer container =
                new RedisMessageListenerContainer();

        // Configure the Redis connection used by the listener.
        container.setConnectionFactory(connectionFactory);

        // Register the existing upload progress subscriber.
        container.addMessageListener(
                uploadProgressSubscriber,
                uploadProgressTopic
        );

        // Register the new AI job progress subscriber.
        container.addMessageListener(
                aiJobProgressSubscriber,
                aiJobProgressTopic
        );

        return container;
    }
}