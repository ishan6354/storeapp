package com.stranger.application.ai.service;

/**
 * Indicates that a worker no longer owns the lease for an AI job.
 *
 * A worker must not complete, fail, or retry a job after losing
 * ownership of its lease.
 */
public class AiJobLeaseLostException extends RuntimeException {

    public AiJobLeaseLostException(String message) {
        super(message);
    }

    public AiJobLeaseLostException(String message, Throwable cause) {
        super(message, cause);
    }
}