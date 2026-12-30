package com.stranger.application.exception;

import java.util.UUID;

/**
 * Thrown when an AI job does not exist or is not accessible
 * to the requesting user.
 */
public class AiJobNotFoundException extends RuntimeException {

    public AiJobNotFoundException(UUID jobId) {

        super("AI job not found: " + jobId);
    }
}