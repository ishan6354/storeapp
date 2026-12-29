package com.stranger.application.web;

import com.stranger.application.storage.DownloadResourceCleanup;
import com.stranger.application.storage.RequestCompletionCleanup;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;

/**
 * Cleans temporary download resources after HTTP response processing.
 *
 * This also covers responses where the resource input stream
 * was never opened, such as an unsatisfiable Range request.
 */
@Component
public class DownloadResourceCleanupInterceptor
        implements HandlerInterceptor {

    private static final Logger log =
            LoggerFactory.getLogger(
                    DownloadResourceCleanupInterceptor.class
            );

    @Override
    public void afterCompletion(
            HttpServletRequest request,
            HttpServletResponse response,
            Object handler,
            Exception exception
    ) {

        RequestCompletionCleanup cleanup =
                DownloadResourceCleanup.take(request);

        if (cleanup == null) {
            return;
        }

        try {

            cleanup.cleanup();

        } catch (IOException | RuntimeException cleanupException) {

            log.error(
                    "Failed to clean temporary download files for request {}",
                    request.getRequestURI(),
                    cleanupException
            );
        }
    }
}