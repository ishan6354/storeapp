package com.stranger.application.ai.client;

/**
 * Represents failures communicating with Stable Diffusion.
 *
 * Retryability helps the background worker distinguish
 * temporary service failures from invalid requests.
 */
public class StableDiffusionClientException extends RuntimeException {

    private final boolean retryable;

    public StableDiffusionClientException(
            String message,
            boolean retryable
    ) {
        super(message);
        this.retryable = retryable;
    }

    public StableDiffusionClientException(
            String message,
            Throwable cause,
            boolean retryable
    ) {
        super(message, cause);
        this.retryable = retryable;
    }

    public boolean isRetryable() {
        return retryable;
    }
}