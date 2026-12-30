package com.stranger.application.websocket;

import lombok.RequiredArgsConstructor;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import org.springframework.messaging.Message;
import org.springframework.messaging.simp.SimpMessageType;

import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.web.socket.EnableWebSocketSecurity;
import org.springframework.security.messaging.access.intercept.MessageMatcherDelegatingAuthorizationManager;


/**
 * Security configuration for StoreApp's STOMP WebSocket connections.
 *
 * Authentication is inherited from the existing HTTP session.
 *
 * Subscription authorization:
 *
 * 1. Upload subscriptions are checked against upload ownership.
 * 2. AI job subscriptions are checked against AI job ownership.
 *
 * Clients cannot publish directly to broker destinations.
 */
@Configuration
@EnableWebSocketSecurity
@RequiredArgsConstructor
public class UploadWebSocketSecurityConfig {

    // Existing upload ownership authorization.
    private final UploadSessionSubscriptionAuthorizationManager uploadAuthorizationManager;

    // New AI job ownership authorization.
    private final AiJobSubscriptionAuthorizationManager aiJobAuthorizationManager;


    /**
     * Defines which incoming STOMP messages are permitted.
     */
    @Bean
    public AuthorizationManager<Message<?>> messageAuthorizationManager(
            MessageMatcherDelegatingAuthorizationManager.Builder messages
    ) {

        messages

                // Require authentication for connection-related messages.
                .nullDestMatcher().authenticated()

                // Allow subscriptions only when the user owns the upload.
                .simpSubscribeDestMatchers("/topic/uploads/{uploadId}")
                .access(uploadAuthorizationManager)

                // Allow subscriptions only when the user owns the AI job.
                .simpSubscribeDestMatchers("/topic/ai-jobs/{jobId}")
                .access(aiJobAuthorizationManager)

                // Clients must never publish directly to broker destinations.
                .simpTypeMatchers(SimpMessageType.MESSAGE).denyAll()

                // Reject every other subscription.
                .simpSubscribeDestMatchers("/topic/**").denyAll()

                // Reject anything not explicitly permitted above.
                .anyMessage().denyAll();

        return messages.build();
    }
}