package com.stranger.application.ai.dto.response;

/**
 * Contains a validated Stable Diffusion PNG response.
 */
public record StableDiffusionGenerationResponse(
        byte[] pngBytes,
        long generationSeed,
        long generationDurationMs,
        int width,
        int height
) {
}