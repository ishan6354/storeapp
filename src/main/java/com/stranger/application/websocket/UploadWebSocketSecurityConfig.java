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
 * Subscription authorization is handled by
 * UploadSessionSubscriptionAuthorizationManager.
 */
@Configuration
@EnableWebSocketSecurity
@RequiredArgsConstructor
public class UploadWebSocketSecurityConfig {

    private final UploadSessionSubscriptionAuthorizationManager uploadAuthorizationManager;


    /**
     * Defines which incoming STOMP messages are permitted.
     */
    @Bean
    public AuthorizationManager<Message<?>> messageAuthorizationManager(
            MessageMatcherDelegatingAuthorizationManager.Builder messages
    ) {

        messages

                // Require authentication for messages without a destination,
                // including connection-related STOMP messages.
                .nullDestMatcher().authenticated()

                // Allow subscriptions only when the authenticated user
                // owns the upload identified in the destination.
                .simpSubscribeDestMatchers("/topic/uploads/{uploadId}")
                .access(uploadAuthorizationManager)

                // Clients must never publish directly to broker destinations.
                .simpTypeMatchers(SimpMessageType.MESSAGE).denyAll()

                // Reject subscriptions to every other topic.
                .simpSubscribeDestMatchers("/topic/**").denyAll()

                // Deny anything not explicitly permitted above.
                .anyMessage().denyAll();

        return messages.build();
    }
}