package com.stranger.application.websocket;

import org.junit.jupiter.api.Test;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.StompWebSocketEndpointRegistration;

import java.util.List;

import static org.mockito.Mockito.*;

class UploadWebSocketConfigTest {

    @Test
    void shouldUseConfiguredOriginsForWebSocket() {

        StompEndpointRegistry registry =
                mock(StompEndpointRegistry.class);

        StompWebSocketEndpointRegistration registration =
                mock(StompWebSocketEndpointRegistration.class);

        when(registry.addEndpoint("/ws"))
                .thenReturn(registration);

        UploadWebSocketConfig config =
                new UploadWebSocketConfig(
                        List.of(
                                "https://frontend.example.com",
                                "http://localhost:5173"
                        )
                );

        config.registerStompEndpoints(registry);

        verify(registry).addEndpoint("/ws");

        verify(registration).setAllowedOrigins(
                "https://frontend.example.com",
                "http://localhost:5173"
        );
    }
}