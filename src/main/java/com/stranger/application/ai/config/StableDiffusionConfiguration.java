package com.stranger.application.ai.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;

/**
 * Configures HTTP communication with Stable Diffusion.
 */
@Configuration
public class StableDiffusionConfiguration {

    @Bean(name = "stableDiffusionRestClient")
    public RestClient stableDiffusionRestClient(
            RestClient.Builder builder,

            @Value("${storeapp.ai.stable-diffusion.base-url:http://localhost:8002}")
            String baseUrl,

            @Value("${storeapp.ai.stable-diffusion.connect-timeout:5s}")
            Duration connectTimeout,

            @Value("${storeapp.ai.stable-diffusion.read-timeout:300s}")
            Duration readTimeout
    ) {

        // Use HTTP/1.1 for compatibility with Uvicorn.
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connectTimeout)
                .build();

        JdkClientHttpRequestFactory requestFactory =
                new JdkClientHttpRequestFactory(httpClient);

        requestFactory.setReadTimeout(readTimeout);

        return builder
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                .build();
    }
}