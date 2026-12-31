package com.stranger.application.ai.client;

/**
 * Indicates that Stable Diffusion rejected a request because
 * another inference currently owns the GPU generator.
 *
 * This is resource contention, not a failed inference attempt.
 */
public final class StableDiffusionGeneratorBusyException
        extends RuntimeException {

    public StableDiffusionGeneratorBusyException(
            String message,
            Throwable cause
    ) {
        super(message, cause);
    }
}