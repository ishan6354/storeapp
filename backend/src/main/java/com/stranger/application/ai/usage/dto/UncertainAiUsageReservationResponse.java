package com.stranger.application.ai.usage.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * Read-only representation of an uncertain AI provider reservation.
 */
public record UncertainAiUsageReservationResponse(
        UUID reservationId,
        UUID ownerId,
        UUID operationId,
        String operationType,
        UUID aiJobId,
        UUID indexVersionId,
        String provider,
        String model,
        String usageFamily,
        int providerAttemptNumber,
        long reservedTokens,
        String providerRequestId,
        Instant createdAt,
        Instant uncertainAt,
        long uncertainDurationMillis
) {
}
