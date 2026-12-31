package com.stranger.application.ai.usage.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * Result of an administrative AI usage reconciliation.
 */
public record AiUsageReservationReconciliationResponse(
        UUID reservationId,
        UUID auditId,
        String status,
        Instant createdAt
) {
}
