package com.stranger.application.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CorsConfigTest {

    @Test
    void shouldAllowConfiguredOriginsAndRejectOthers() {

        List<String> origins = List.of(
                "https://frontend.example.com",
                "http://localhost:5173"
        );

        CorsConfig config = new CorsConfig(origins);

        UrlBasedCorsConfigurationSource source =
                config.corsConfigurationSource();

        MockHttpServletRequest request =
                new MockHttpServletRequest("GET", "/api/objects");

        CorsConfiguration cors =
                source.getCorsConfiguration(request);

        assertNotNull(cors);

        assertEquals(
                origins,
                cors.getAllowedOrigins()
        );

        assertEquals(
                "https://frontend.example.com",
                cors.checkOrigin("https://frontend.example.com")
        );

        assertNull(
                cors.checkOrigin("https://malicious.example.com")
        );

        assertTrue(cors.getAllowCredentials());

        assertFalse(
                cors.getAllowedOrigins().contains("*")
        );
    }
}