package com.stranger.application.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

@Configuration
public class CorsConfig {

    // Defines which frontend origins can communicate with StoreApp's HTTP API.
    @Bean
    public UrlBasedCorsConfigurationSource corsConfigurationSource() {

        CorsConfiguration configuration = new CorsConfiguration();

        // Allow the two frontend origins used during local development.
        configuration.setAllowedOrigins(List.of(
                "http://localhost:5173",
                "http://127.0.0.1:5173"
        ));

        // Allow the HTTP methods used by StoreApp.
        configuration.setAllowedMethods(List.of(
                "GET",
                "POST",
                "PUT",
                "PATCH",
                "DELETE",
                "OPTIONS",
                "HEAD"
        ));

        // Allow request headers sent by the frontend.
        configuration.setAllowedHeaders(List.of("*"));

        // Allow the browser to access the downloaded filename header.
        configuration.setExposedHeaders(List.of(
                HttpHeaders.CONTENT_DISPOSITION
        ));

        // Required because authentication uses browser session cookies.
        configuration.setAllowCredentials(true);

        // Cache successful preflight responses for one hour.
        configuration.setMaxAge(3600L);

        // Register these rules for all StoreApp REST API endpoints.
        UrlBasedCorsConfigurationSource source =
                new UrlBasedCorsConfigurationSource();

        source.registerCorsConfiguration("/api/**", configuration);

        return source;
    }
}