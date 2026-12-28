package com.stranger.application.ai.dto.response;

import com.stranger.application.ai.domain.AiJob;
import com.stranger.application.ai.domain.AiJobStatus;
import com.stranger.application.ai.domain.AiJobType;

import java.time.Instant;
import java.util.UUID;


/**
 * Represents the information about an AI job returned to the client.
 *
 * We deliberately return a DTO rather than exposing the JPA entity.
 *
 * This prevents internal persistence details from becoming
 * part of the public API contract.
 */
public record AiJobResponse(

        // Unique AI job identifier.
        UUID id,

        // Requested AI operation.
        AiJobType jobType,

        // Current processing state.
        AiJobStatus status,

        // Input StoreApp object.
        UUID inputObjectId,

        // Generated output StoreApp object.
        UUID outputObjectId,

        // Current processing progress.
        int progressPercent,

        // Human-readable processing stage.
        String statusMessage,

        // AI-generated textual or structured result.
        String resultPayload,

        // Error information, if processing failed.
        String errorCode,

        String errorMessage,

        // Retry information.
        int attemptCount,

        int maxAttempts,

        // Lifecycle timestamps.
        Instant createdAt,

        Instant updatedAt,

        Instant startedAt,

        Instant completedAt,

        Instant cancelledAt

) {

    /**
     * Converts an AI job entity into an API response.
     *
     * This keeps entity-to-response mapping in one place.
     */
    public static AiJobResponse from(AiJob job) {

        /*
         * VLM descriptions are internal indexing metadata.
         *
         * Keep the description in PostgreSQL so the internal
         * image-indexing worker can access it, but never include
         * it in a client-facing AI job response.
         */
        // Never expose results produced by internal pipeline jobs.
        String visibleResultPayload =
                job.getJobType().isInternal()
                        ? null
                        : job.getResultPayload();

        return new AiJobResponse(
                job.getId(),
                job.getJobType(),
                job.getStatus(),
                job.getInputObjectId(),
                job.getOutputObjectId(),
                job.getProgressPercent(),
                job.getStatusMessage(),
                visibleResultPayload,
                job.getErrorCode(),
                job.getErrorMessage(),
                job.getAttemptCount(),
                job.getMaxAttempts(),
                job.getCreatedAt(),
                job.getUpdatedAt(),
                job.getStartedAt(),
                job.getCompletedAt(),
                job.getCancelledAt()
        );
    }
}