package com.stranger.application.ai.client;


/**
 * Represents communication failures involving the VLM service.
 *
 * Examples:
 *
 * - FastAPI is unavailable.
 * - The inference request times out.
 * - FastAPI returns an unsuccessful HTTP response.
 * - FastAPI returns an invalid response.
 */
public class VlmClientException extends RuntimeException {

    public VlmClientException(String message) {
        super(message);
    }

    public VlmClientException(String message, Throwable cause) {
        super(message, cause);
    }
}