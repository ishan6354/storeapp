package com.stranger.application.ai.dto.response;


/**
 * Represents the response returned by the FastAPI VLM service.
 *
 * FastAPI JSON:
 *
 * {
 *     "answer": "Cat.",
 *     "generation_time_seconds": 41.638
 * }
 */
public record VlmInferenceResponse(

        // Generated answer from PaliGemma.
        String answer,

        // Time spent generating the answer.
        double generationTimeSeconds

) {
}