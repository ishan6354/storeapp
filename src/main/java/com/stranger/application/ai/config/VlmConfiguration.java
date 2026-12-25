package com.stranger.application.ai.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

import org.springframework.http.client.JdkClientHttpRequestFactory;

import java.net.http.HttpClient;
import java.time.Duration;


/**
 * Configures HTTP communication with the FastAPI VLM service.
 *
 * Spring Boot communicates with PaliGemma through FastAPI.
 *
 * Model inference can take several seconds, so the response
 * timeout must be considerably longer than normal API calls.
 */
@Configuration
public class VlmConfiguration {

    @Bean(name = "vlmRestClient")
    public RestClient vlmRestClient(
            RestClient.Builder builder,

            @Value("${storeapp.ai.vlm.base-url:http://localhost:8000}")
            String baseUrl,

            @Value("${storeapp.ai.vlm.connect-timeout:5s}")
            Duration connectTimeout,

            @Value("${storeapp.ai.vlm.read-timeout:180s}")
            Duration readTimeout
    ) {

        // Configure the underlying Java HTTP client.
        HttpClient httpClient = HttpClient.newBuilder()

                // Force HTTP/1.1.
                // Uvicorn does not support the HTTP/1.1 h2c upgrade.
                // This prevents Java from sending an unsupported
                // HTTP/2 upgrade request to the FastAPI service.
                .version(HttpClient.Version.HTTP_1_1)

                .connectTimeout(connectTimeout)
                .build();

        // Configure response timeout.
        JdkClientHttpRequestFactory requestFactory =
                new JdkClientHttpRequestFactory(httpClient);

        requestFactory.setReadTimeout(readTimeout);

        // Build one reusable HTTP client for the VLM service.
        return builder
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                .build();
    }
}