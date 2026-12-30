package com.stranger.application.ai.dto.request;

import com.stranger.application.ai.domain.AiJobType;

import jakarta.validation.constraints.NotNull;

import tools.jackson.databind.JsonNode;

import java.util.UUID;


/**
 * Represents a request to create an AI processing job.
 *
 * Example:
 *
 * {
 *   "jobType": "IMAGE_ANALYSIS",
 *   "inputObjectId": "uuid",
 *   "parameters": {
 *     "question": "Describe this image"
 *   }
 * }
 *
 * The parameters field contains operation-specific settings.
 */
public record CreateAiJobRequest(

        // Requested AI operation.
        @NotNull(message = "AI job type is required.")
        AiJobType jobType,

        // Existing StoreApp object to process, when required.
        UUID inputObjectId,

        // Additional parameters specific to the AI operation.
        JsonNode parameters

) {
}