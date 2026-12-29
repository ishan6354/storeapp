package com.stranger.application.config;

import com.stranger.application.web.DownloadResourceCleanupInterceptor;

import lombok.RequiredArgsConstructor;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@RequiredArgsConstructor
public class DownloadResourceCleanupWebMvcConfig
        implements WebMvcConfigurer {

    private final DownloadResourceCleanupInterceptor cleanupInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {

        registry.addInterceptor(cleanupInterceptor);
    }
}