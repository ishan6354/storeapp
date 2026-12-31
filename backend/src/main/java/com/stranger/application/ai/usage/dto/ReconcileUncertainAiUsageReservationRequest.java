package com.stranger.application.ai.usage.dto;

/**
 * Administrator-supplied evidence for reconciling one uncertain reservation.
 */
public record ReconcileUncertainAiUsageReservationRequest(
        long actualInputTokens,
        long actualOutputTokens,
        String providerRequestId,
        String reason
) {
}
